package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class TLayer(
    var text: String,
    var nx: Float,          // centre, normalised to image width
    var ny: Float,          // baseline, normalised to image height
    var sizeFrac: Float,    // text size as a fraction of image height
    var color: Int
)

enum class EditMode { VIEW, REMOVE, CUTOUT, CROP, TEXT, TAP, MOVE, LAYERS }

/**
 * The one canvas of the editor. Draws the working bitmap fit-centre,
 * plus the live overlay of the active tool: the red removal mask, the
 * cutout preview over a checkerboard, the crop frame, the text layers.
 * All touch work happens in image coordinates.
 */
class EditorView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    var image: Bitmap? = null
        set(v) {
            val old = field
            field = v; mask = null; alphaMask = null; cutPreview = null; selectMask = null; tapMarker = null
            // A crop frame belongs to one picture size. After an upscale or
            // an undo across a crop, the old frame pointed at the wrong
            // pixels; it now resets to the whole new picture.
            if (v != null && cropRect != null && (old == null || old.width != v.width || old.height != v.height)) {
                cropRect = RectF(0f, 0f, v.width.toFloat(), v.height.toFloat())
            }
            invalidate()
        }
    var original: Bitmap? = null
    var showOriginal: Boolean = false
        set(v) { field = v; invalidate() }
    var mode: EditMode = EditMode.VIEW
        set(v) { field = v; invalidate() }

    /** Live colour preview (Adjust / Filter) drawn over the working bitmap. */
    var previewMatrix: ColorMatrix? = null
        set(v) { field = v; invalidate() }

    var brushRadiusImg: Float = 60f           // in image pixels
    var brushRestore: Boolean = false         // CUTOUT: false = erase, true = restore
    var mask: Bitmap? = null                  // REMOVE strokes: white on transparent
    var alphaMask: Bitmap? = null             // CUTOUT mask: white keep, black cut
    var cutPreview: Bitmap? = null            // CUTOUT live preview (small)
    var selectMask: Bitmap? = null            // TAP selection: white = selected
    var tapMarker: PointF? = null             // TAP last touch, image coordinates
    var onTapPoint: ((PointF) -> Unit)? = null

    // MOVE: the photo floats inside its own frame (image pixels + factor).
    var moveScale: Float = 1f
    var moveDx: Float = 0f
    var moveDy: Float = 0f
    private var moveLast: PointF? = null
    var onStrokeEnd: (() -> Unit)? = null
    var onCropChanged: (() -> Unit)? = null

    var cropRect: RectF? = null               // image coordinates
    var cropRatio: Float? = null              // width / height, null = free

    val layers = mutableListOf<TLayer>()
    var selectedLayer: Int = -1
    var onLayerSelected: ((Int) -> Unit)? = null
    var onTextDragStart: (() -> Unit)? = null      // before the first real move: history step
    var onTextChanged: (() -> Unit)? = null        // after a drag that moved: draft is dirty
    private var textMoved = false

    // Photo layers (PhotoLayers architecture): drawn above the base
    // photo, below the text layers, in list order (first = bottom).
    val pLayers = mutableListOf<PLayer>()
    var selectedPLayer: Int = -1
    var layerBrush: Int = 0               // 0 = move, 1 = erase, 2 = restore
    var onPLayerSelected: ((Int) -> Unit)? = null
    var onPLayerChanged: (() -> Unit)? = null
    var onPLayerDragStart: (() -> Unit)? = null
    private var pDragMode = 0             // 1 = move, 2 = scale/rotate handle
    private var pDragLast: PointF? = null
    private var pHandle: FloatArray? = null  // dist0, ang0, scale0, rot0
    private var pLastLocal: PointF? = null

    private val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val strokePaint = Paint().apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        isAntiAlias = true
    }
    private var lastImgPt: PointF? = null
    private var dragLayer = -1
    private var dragOff = PointF()
    private var cropDrag: Int = 0             // 1 = move, 2 = resize corner
    private var cropLast = PointF()

    // --- geometry ---
    private fun fit(): RectF {
        val b = image ?: return RectF()
        if (width == 0 || height == 0) return RectF()
        val s = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * s; val h = b.height * s
        return RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }
    private fun fitOf(b: Bitmap): RectF {
        if (width == 0 || height == 0) return RectF()
        val s = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * s; val h = b.height * s
        return RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }
    fun scaleNow(): Float {
        val b = image ?: return 1f
        val f = fit(); return if (b.width == 0) 1f else f.width() / b.width
    }
    fun toImage(x: Float, y: Float): PointF {
        val f = fit(); val s = scaleNow()
        return PointF((x - f.left) / s, (y - f.top) / s)
    }
    private fun toViewX(ix: Float): Float = fit().left + ix * scaleNow()
    private fun toViewY(iy: Float): Float = fit().top + iy * scaleNow()

    fun ensureMask(): Bitmap {
        val b = image!!
        if (mask == null || mask!!.width != b.width || mask!!.height != b.height) {
            mask = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        }
        return mask!!
    }
    fun ensureAlphaMask(fromCurrent: Boolean): Bitmap {
        val b = image!!
        if (alphaMask == null || alphaMask!!.width != b.width || alphaMask!!.height != b.height) {
            alphaMask = if (fromCurrent) Imaging.alphaFromBitmap(b)
            else Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        }
        return alphaMask!!
    }
    fun clearMask() { mask?.eraseColor(Color.TRANSPARENT); invalidate() }
    fun maskHasPaint(): Boolean {
        val m = mask ?: return false
        val s = Imaging.scaled(m, 96)
        val px = IntArray(s.width * s.height); s.getPixels(px, 0, s.width, 0, 0, s.width, s.height)
        return px.any { Color.alpha(it) > 40 }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Pal.bgDeep)
        val b = image ?: return
        val f = fit()
        val src = if (showOriginal && original != null) original!! else b
        // The original keeps its own shape: after a crop or an upscale it
        // no longer matches the working picture, and drawing it into the
        // working frame stretched it.
        val of = if (src === b) f else fitOf(src)

        if (mode == EditMode.MOVE && !showOriginal) {
            drawChecker(canvas, f)
            val s = scaleNow()
            val w = f.width() * moveScale; val h = f.height() * moveScale
            val cx = f.centerX() + moveDx * s; val cy = f.centerY() + moveDy * s
            val dst = RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
            canvas.save(); canvas.clipRect(f)
            canvas.drawBitmap(src, null, dst, imgPaint)
            canvas.restore()
        } else if (mode == EditMode.CUTOUT && cutPreview != null && !showOriginal) {
            drawChecker(canvas, f)
            canvas.drawBitmap(cutPreview!!, null, f, imgPaint)
        } else {
            if (mode == EditMode.CUTOUT) drawChecker(canvas, f)
            val p = Paint(Paint.FILTER_BITMAP_FLAG)
            if (!showOriginal) previewMatrix?.let { p.colorFilter = ColorMatrixColorFilter(it) }
            canvas.drawBitmap(src, null, of, p)
        }

        if (!showOriginal && pLayers.isNotEmpty()) {
            canvas.save()
            canvas.translate(f.left, f.top)
            val s = scaleNow(); canvas.scale(s, s)
            for (l in pLayers) Layers.drawLayer(canvas, l)
            canvas.restore()
            if (mode == EditMode.LAYERS && selectedPLayer in pLayers.indices) {
                val l = pLayers[selectedPLayer]
                val corners = listOf(
                    l.toBase(0f, 0f), l.toBase(l.bitmap.width.toFloat(), 0f),
                    l.toBase(l.bitmap.width.toFloat(), l.bitmap.height.toFloat()),
                    l.toBase(0f, l.bitmap.height.toFloat()))
                val frame = Paint().apply {
                    style = Paint.Style.STROKE; strokeWidth = context.dpf(1.2f)
                    color = Pal.accent; isAntiAlias = true
                    pathEffect = android.graphics.DashPathEffect(floatArrayOf(9f, 7f), 0f)
                }
                for (i in corners.indices) {
                    val a = corners[i]; val b2 = corners[(i + 1) % corners.size]
                    canvas.drawLine(toViewX(a.x), toViewY(a.y), toViewX(b2.x), toViewY(b2.y), frame)
                }
                val hp = l.handlePoint()
                canvas.drawCircle(toViewX(hp.x), toViewY(hp.y), context.dpf(11f),
                    Paint().apply { color = Pal.accent; isAntiAlias = true })
                canvas.drawCircle(toViewX(hp.x), toViewY(hp.y), context.dpf(4.5f),
                    Paint().apply { color = Pal.bgDeep; isAntiAlias = true })
            }
        }

        if (mode == EditMode.REMOVE && mask != null && !showOriginal) {
            val p = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                alpha = 120
                colorFilter = PorterDuffColorFilter(Pal.maskRed, PorterDuff.Mode.SRC_IN)
            }
            canvas.drawBitmap(mask!!, null, f, p)
            lastImgPt?.let { drawBrushRing(canvas, it) }
        }
        if (mode == EditMode.CUTOUT) lastImgPt?.let { if (cutPreview != null) drawBrushRing(canvas, it) }

        if (mode == EditMode.TAP && !showOriginal) {
            selectMask?.let { sm ->
                val p = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    alpha = 110
                    colorFilter = PorterDuffColorFilter(Pal.accentBright, PorterDuff.Mode.SRC_IN)
                }
                canvas.drawBitmap(sm, null, f, p)
            }
            tapMarker?.let { tp ->
                val ring = Paint().apply {
                    style = Paint.Style.STROKE; strokeWidth = context.dpf(2f)
                    color = Pal.accentBright; isAntiAlias = true
                }
                canvas.drawCircle(toViewX(tp.x), toViewY(tp.y), context.dpf(13f), ring)
                canvas.drawCircle(toViewX(tp.x), toViewY(tp.y), context.dpf(2.5f),
                    Paint().apply { color = Pal.accentBright; isAntiAlias = true })
            }
        }

        // "Before" means before: text is an edit too, so it hides with the photo layers.
        if (!showOriginal) drawLayers(canvas)

        if (mode == EditMode.CROP && !showOriginal) drawCrop(canvas)
    }

    private fun drawBrushRing(canvas: Canvas, imgPt: PointF) {
        val r = brushRadiusImg * scaleNow()
        val p = Paint().apply {
            style = Paint.Style.STROKE; strokeWidth = context.dpf(1.5f).toFloat()
            color = Pal.accentBright; isAntiAlias = true
        }
        canvas.drawCircle(toViewX(imgPt.x), toViewY(imgPt.y), r, p)
    }

    private val checkerPaint: Paint by lazy {
        val sz = 24
        val cb = Bitmap.createBitmap(sz * 2, sz * 2, Bitmap.Config.ARGB_8888)
        val cc = Canvas(cb)
        val p1 = Paint().apply { color = Color.parseColor("#2A2A30") }
        val p2 = Paint().apply { color = Color.parseColor("#1C1C21") }
        cc.drawRect(0f, 0f, sz.toFloat(), sz.toFloat(), p1)
        cc.drawRect(sz.toFloat(), sz.toFloat(), sz * 2f, sz * 2f, p1)
        cc.drawRect(sz.toFloat(), 0f, sz * 2f, sz.toFloat(), p2)
        cc.drawRect(0f, sz.toFloat(), sz.toFloat(), sz * 2f, p2)
        Paint().apply {
            shader = android.graphics.BitmapShader(cb, android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT)
        }
    }

    private fun drawChecker(canvas: Canvas, f: RectF) {
        canvas.save(); canvas.clipRect(f); canvas.drawRect(f, checkerPaint); canvas.restore()
    }

    private fun layerPaint(layer: TLayer, forExport: Boolean, imgH: Int): Paint = Paint().apply {
        color = layer.color
        textSize = layer.sizeFrac * imgH
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
        setShadowLayer(layer.sizeFrac * imgH * 0.04f, 0f, layer.sizeFrac * imgH * 0.02f, 0x99000000.toInt())
    }

    private fun drawLayers(canvas: Canvas) {
        val b = image ?: return
        val s = scaleNow()
        layers.forEachIndexed { i, layer ->
            val p = layerPaint(layer, false, b.height)
            p.textSize = layer.sizeFrac * b.height * s
            p.setShadowLayer(2f, 0f, 1f, 0x99000000.toInt())
            val x = toViewX(layer.nx * b.width)
            val y = toViewY(layer.ny * b.height)
            canvas.drawText(layer.text, x, y, p)
            if (mode == EditMode.TEXT && i == selectedLayer) {
                val w = p.measureText(layer.text) / 2 + context.dpf(8f)
                val box = Paint().apply {
                    style = Paint.Style.STROKE; strokeWidth = context.dpf(1f).toFloat()
                    color = Pal.accent; isAntiAlias = true
                    pathEffect = android.graphics.DashPathEffect(floatArrayOf(10f, 8f), 0f)
                }
                canvas.drawRect(x - w, y - p.textSize * 1.05f, x + w, y + p.textSize * 0.3f, box)
            }
        }
    }

    private fun drawCrop(canvas: Canvas) {
        val r = cropRect ?: return
        val f = fit()
        val vx = toViewX(r.left); val vy = toViewY(r.top); val vx2 = toViewX(r.right); val vy2 = toViewY(r.bottom)
        val dim = Paint().apply { color = 0xB3000000.toInt() }
        canvas.drawRect(f.left, f.top, f.right, vy, dim)
        canvas.drawRect(f.left, vy2, f.right, f.bottom, dim)
        canvas.drawRect(f.left, vy, vx, vy2, dim)
        canvas.drawRect(vx2, vy, f.right, vy2, dim)
        val border = Paint().apply {
            style = Paint.Style.STROKE; strokeWidth = context.dpf(1.5f).toFloat(); color = Pal.accentBright; isAntiAlias = true
        }
        canvas.drawRect(vx, vy, vx2, vy2, border)
        val handle = Paint().apply { color = Pal.accent; isAntiAlias = true }
        canvas.drawCircle(vx2, vy2, context.dpf(11f).toFloat(), handle)
        val inner = Paint().apply { color = Pal.bgDeep; isAntiAlias = true }
        canvas.drawCircle(vx2, vy2, context.dpf(4.5f).toFloat(), inner)
    }

    /** Flatten working bitmap + photo layers + text layers into one export bitmap. */
    fun flatten(): Bitmap {
        val b = image!!
        val out = Imaging.copy(b)
        val c = Canvas(out)
        for (l in pLayers) Layers.drawLayer(c, l)
        for (layer in layers) {
            val p = layerPaint(layer, true, b.height)
            c.drawText(layer.text, layer.nx * b.width, layer.ny * b.height, p)
        }
        return out
    }

    // --- touch ---

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = image ?: return super.onTouchEvent(e)
        when (mode) {
            EditMode.REMOVE, EditMode.CUTOUT -> {
                val pt = toImage(e.x, e.y)
                val target = if (mode == EditMode.REMOVE) ensureMask() else ensureAlphaMask(false)
                val c = Canvas(target)
                strokePaint.strokeWidth = brushRadiusImg * 2
                strokePaint.color = when {
                    mode == EditMode.REMOVE -> Color.WHITE
                    brushRestore -> Color.WHITE
                    else -> Color.BLACK
                }
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        c.drawCircle(pt.x, pt.y, brushRadiusImg, Paint().apply { color = strokePaint.color; isAntiAlias = true })
                        lastImgPt = pt; invalidate(); return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val lp = lastImgPt
                        if (lp != null) c.drawLine(lp.x, lp.y, pt.x, pt.y, strokePaint)
                        else c.drawCircle(pt.x, pt.y, brushRadiusImg, Paint().apply { color = strokePaint.color })
                        lastImgPt = pt; invalidate(); return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        lastImgPt = null; invalidate(); onStrokeEnd?.invoke(); return true
                    }
                }
            }
            EditMode.CROP -> {
                val r = cropRect ?: return super.onTouchEvent(e)
                val pt = toImage(e.x, e.y)
                val cornerDist = abs(pt.x - r.right) + abs(pt.y - r.bottom)
                val cornerThresh = 90f / scaleNow()
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        cropDrag = if (cornerDist < cornerThresh * 2) 2 else if (r.contains(pt.x, pt.y)) 1 else 0
                        cropLast = pt; return cropDrag != 0
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = pt.x - cropLast.x; val dy = pt.y - cropLast.y
                        if (cropDrag == 1) {
                            val w = r.width(); val h = r.height()
                            var nx = r.left + dx; var ny = r.top + dy
                            nx = nx.coerceIn(0f, b.width - w); ny = ny.coerceIn(0f, b.height - h)
                            r.set(nx, ny, nx + w, ny + h)
                        } else if (cropDrag == 2) {
                            var nr = (pt.x).coerceIn(r.left + 40f, b.width.toFloat())
                            var nb = if (cropRatio != null) r.top + (nr - r.left) / cropRatio!!
                            else pt.y.coerceIn(r.top + 40f, b.height.toFloat())
                            if (nb > b.height) { nb = b.height.toFloat(); if (cropRatio != null) nr = r.left + (nb - r.top) * cropRatio!! }
                            r.right = nr; r.bottom = nb
                        }
                        cropLast = pt; invalidate(); return cropDrag != 0
                    }
                    MotionEvent.ACTION_UP -> { if (cropDrag != 0) onCropChanged?.invoke(); cropDrag = 0; return true }
                }
            }
            EditMode.MOVE -> {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        moveLast = PointF(e.x, e.y); return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val lp = moveLast
                        if (lp != null) {
                            val s = scaleNow()
                            moveDx += (e.x - lp.x) / s
                            moveDy += (e.y - lp.y) / s
                            moveLast = PointF(e.x, e.y)
                            invalidate()
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { moveLast = null; return true }
                }
                return true
            }
            EditMode.LAYERS -> {
                val pt = toImage(e.x, e.y)
                val li = selectedPLayer
                if (layerBrush != 0) {
                    if (li !in pLayers.indices) return true
                    val layer = pLayers[li]
                    val mask = layer.alphaMask ?: Bitmap.createBitmap(
                        layer.bitmap.width, layer.bitmap.height, Bitmap.Config.ARGB_8888
                    ).apply { eraseColor(Color.WHITE) }.also { layer.alphaMask = it }
                    val local = layer.toLocal(pt.x, pt.y)
                    val mc = Canvas(mask)
                    val r = brushRadiusImg / max(layer.scale, 0.01f)
                    val mp = Paint().apply {
                        color = if (layerBrush == 1) Color.BLACK else Color.WHITE
                        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
                        strokeWidth = r * 2; isAntiAlias = true
                    }
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            parent?.requestDisallowInterceptTouchEvent(true)
                            onPLayerDragStart?.invoke()
                            mc.drawCircle(local.x, local.y, r, Paint(mp).apply { style = Paint.Style.FILL })
                            pLastLocal = local
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val lp = pLastLocal
                            if (lp != null) mc.drawLine(lp.x, lp.y, local.x, local.y, mp)
                            pLastLocal = local
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            pLastLocal = null
                            layer.invalidateEff()
                        }
                    }
                    layer.effDirty = true
                    invalidate(); return true
                }
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        pDragMode = 0
                        if (li in pLayers.indices) {
                            val layer = pLayers[li]
                            val hp = layer.handlePoint()
                            val hvx = toViewX(hp.x); val hvy = toViewY(hp.y)
                            val distH = kotlin.math.hypot((e.x - hvx).toDouble(), (e.y - hvy).toDouble())
                            if (distH < context.dpf(34f)) {
                                val cvx = toViewX(layer.cx); val cvy = toViewY(layer.cy)
                                val d0 = kotlin.math.hypot((e.x - cvx).toDouble(), (e.y - cvy).toDouble()).toFloat()
                                val a0 = Math.toDegrees(kotlin.math.atan2((e.y - cvy).toDouble(), (e.x - cvx).toDouble())).toFloat()
                                pHandle = floatArrayOf(max(d0, 1f), a0, layer.scale, layer.rotation)
                                pDragMode = 2
                                onPLayerDragStart?.invoke()
                                return true
                            }
                        }
                        for (i in pLayers.indices.reversed()) {
                            val layer = pLayers[i]
                            if (layer.visible && layer.hit(pt.x, pt.y)) {
                                if (selectedPLayer != i) {
                                    selectedPLayer = i
                                    onPLayerSelected?.invoke(i)
                                }
                                pDragMode = 1
                                pDragLast = pt
                                onPLayerDragStart?.invoke()
                                invalidate(); return true
                            }
                        }
                        if (selectedPLayer != -1) { selectedPLayer = -1; onPLayerSelected?.invoke(-1) }
                        invalidate(); return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (li !in pLayers.indices) return true
                        val layer = pLayers[li]
                        if (pDragMode == 1) {
                            val lp = pDragLast
                            if (lp != null) {
                                layer.cx += pt.x - lp.x
                                layer.cy += pt.y - lp.y
                            }
                            pDragLast = pt
                            invalidate()
                        } else if (pDragMode == 2) {
                            val h = pHandle
                            if (h != null) {
                                val cvx = toViewX(layer.cx); val cvy = toViewY(layer.cy)
                                val d = kotlin.math.hypot((e.x - cvx).toDouble(), (e.y - cvy).toDouble()).toFloat()
                                val a = Math.toDegrees(kotlin.math.atan2((e.y - cvy).toDouble(), (e.x - cvx).toDouble())).toFloat()
                                layer.scale = (h[2] * d / h[0]).coerceIn(0.02f, 20f)
                                layer.rotation = h[3] + (a - h[1])
                            }
                            invalidate()
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (pDragMode != 0) onPLayerChanged?.invoke()
                        pDragMode = 0; pHandle = null; pDragLast = null
                        return true
                    }
                }
                return true
            }
            EditMode.TAP -> {
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    val pt = toImage(e.x, e.y)
                    // A tap on the empty band around the photo selects nothing.
                    if (pt.x < 0f || pt.y < 0f || pt.x >= b.width || pt.y >= b.height) return true
                    tapMarker = pt
                    invalidate()
                    onTapPoint?.invoke(pt)
                    return true
                }
                return true
            }
            EditMode.TEXT -> {
                val pt = toImage(e.x, e.y)
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragLayer = hitLayer(pt)
                        textMoved = false
                        if (dragLayer >= 0) {
                            val layer = layers[dragLayer]
                            dragOff = PointF(layer.nx * b.width - pt.x, layer.ny * b.height - pt.y)
                            selectedLayer = dragLayer
                            onLayerSelected?.invoke(dragLayer)
                            invalidate()
                        }
                        return dragLayer >= 0
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (dragLayer >= 0) {
                            val layer = layers[dragLayer]
                            if (!textMoved) { textMoved = true; onTextDragStart?.invoke() }
                            layer.nx = ((pt.x + dragOff.x) / b.width).coerceIn(0f, 1f)
                            layer.ny = ((pt.y + dragOff.y) / b.height).coerceIn(0f, 1f)
                            invalidate(); return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragLayer >= 0 && textMoved) onTextChanged?.invoke()
                        dragLayer = -1; textMoved = false; return true
                    }
                }
            }
            else -> return super.onTouchEvent(e)
        }
        return super.onTouchEvent(e)
    }

    private fun hitLayer(pt: PointF): Int {
        val b = image ?: return -1
        val p = Paint()
        for (i in layers.indices.reversed()) {
            val layer = layers[i]
            p.textSize = layer.sizeFrac * b.height
            val w = p.measureText(layer.text) / 2 + 30f
            val cx = layer.nx * b.width; val by = layer.ny * b.height
            if (abs(pt.x - cx) <= w && pt.y >= by - layer.sizeFrac * b.height * 1.2f && pt.y <= by + layer.sizeFrac * b.height * 0.4f) return i
        }
        return -1
    }
}
