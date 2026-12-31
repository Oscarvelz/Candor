package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import com.oscarvelz.candor.engine.By
import com.oscarvelz.candor.engine.Guide
import com.oscarvelz.candor.engine.MaskSet
import com.oscarvelz.candor.engine.Part
import com.oscarvelz.candor.engine.Placing
import com.oscarvelz.candor.engine.Plate
import com.oscarvelz.candor.engine.Stroker

enum class EditMode { VIEW, REMOVE, CUTOUT, CROP, TEXT, TAP, MOVE, LAYERS, MASK }

/**
 * The one canvas of the editor. The picture itself is composed off the UI
 * thread by [Compositor] for exactly the part and size on screen, and this
 * view draws the last finished frame, so a finger never waits for pixels.
 * One finger works, two fingers zoom and pan, in every tool. Once a pen has
 * touched the canvas, the pen paints and the fingers only move the photo.
 */
class EditorView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    // ---------- the document ----------

    var image: Bitmap? = null
        set(v) {
            val old = field
            field = v; mask = null; alphaMask = null; selectMask = null; taps.clear()
            moveScale = 1f; moveDx = 0f; moveDy = 0f; moveRot = 0f
            if (v != null && (old == null || old.width != v.width || old.height != v.height)) {
                // A crop frame belongs to one picture size.
                cropRect = RectF(0f, 0f, v.width.toFloat(), v.height.toFloat()); cropAngle = 0f
                fitView()
                frame = null
            }
            refresh()
        }
    var original: Bitmap? = null
    /** Shown in place of the picture while a RAW setting is being moved. */
    var standIn: Bitmap? = null
        set(v) { field = v; refresh(v != null) }
    val pLayers = mutableListOf<PLayer>()
    val layers = mutableListOf<TLayer>()
    var selectedPLayer: Int = -1
    var selectedLayer: Int = -1
    /** More layers picked beside the selected one, by id. */
    val picked = LinkedHashSet<Long>()

    /** Everything that moves with layer [l]: its group and what is picked beside it. */
    fun together(l: PLayer): List<PLayer> = pLayers.filter { it.kind == Kind.PHOTO && !it.locked && (it === l || (l.group != 0L && it.group == l.group) || (pLayers.getOrNull(selectedPLayer) === l && (it.id in picked || (it.group != 0L && pLayers.any { p -> p.id in picked && p.group == it.group })))) }

    /** Move, turn and grow a set around a point. */
    fun carry(set: List<PLayer>, dx: Float, dy: Float, k: Float = 1f, turn: Float = 0f, px: Float = 0f, py: Float = 0f) { val a = Math.toRadians(turn.toDouble()); val c = cos(a).toFloat(); val s = sin(a).toFloat()
        for (l in set) { val x = (l.cx - px) * k; val y = (l.cy - py) * k; l.cx = px + x * c - y * s + dx; l.cy = py + x * s + y * c + dy; l.scale *= k; l.rotation += turn } }

    var showOriginal: Boolean = false
        set(v) { field = v; invalidate() }
    var mode: EditMode = EditMode.VIEW
        set(v) {
            if (field == EditMode.CROP || v == EditMode.CROP) fitView()
            field = v; refresh()
        }

    // ---------- tools ----------

    var brushRadiusImg: Float = 60f           // in image pixels
    var brushSoft: Float = 0.35f              // 0 hard .. 1 airbrush (masks only)
    var brushFlow: Int = 255
    var brushRestore: Boolean = false         // CUTOUT: false = erase, true = restore
    var layerBrush: Int = 0                   // 0 = move, 1 = hide, 2 = show
    /** Heal and clone: the place to copy from, and once a stroke has begun, how far that is from the brush. */
    var copyFrom: PointF? = null
    var copyShift: PointF? = null
    var copying = false
    var mask: Bitmap? = null                  // REMOVE strokes: white on transparent
    var alphaMask: Bitmap? = null             // CUTOUT mask: white keep, black cut
    private var alphaVersion = 0
    var selectMask: Bitmap? = null            // TAP selection: white = selected
    val taps = mutableListOf<Pair<PointF, Boolean>>()
    var onTapPoint: ((PointF) -> Unit)? = null
    /** The next tap picks a color, whatever tool is open. */
    /** The lamp stands somewhere new: its light has to be worked out again. */
    var onLampMoved: (() -> Unit)? = null
    var pickOnce: ((PointF) -> Unit)? = null

    /** Brushes stay on the side of an edge they were started on. */
    var brushEdges = false
    /** A pen was used on this canvas: fingers stop painting until [fingerPaints] is set. */
    var penSeen = false; private set
    var fingerPaints = false
    var onPenSeen: (() -> Unit)? = null

    // MASK: which piece of the selected layer's mask is in hand.
    var maskPart = 0
    /** 0 looks or handles, 1 paint, 2 erase, 3 tap. */
    var maskHand = 0
    /** Show what the selected mask covers. */
    var maskWash = false
        set(v) { if (field != v) { field = v; refresh() } }
    private val maskLayer: PLayer? get() = pLayers.getOrNull(selectedPLayer)?.takeIf { mode == EditMode.MASK && it.mask != null }
    private val piece: Part? get() = maskLayer?.mask?.parts?.getOrNull(maskPart)
    /** A handle moved or a stroke was painted: the panel may want to follow. */
    var onPieceChanged: (() -> Unit)? = null

    private fun putPiece(q: Part, live: Boolean = true) { val l = maskLayer ?: return; val m = l.mask!!
        l.mask = m.with(parts = m.parts.mapIndexed { i, p -> if (i == maskPart) q else p }); refresh(live) }

    var moveScale = 1f; var moveDx = 0f; var moveDy = 0f; var moveRot = 0f
    var moveGround: Int? = null
        set(v) { field = v; refresh() }

    var cropRect: RectF? = null               // straightened image coordinates
    var cropRatio: Float? = null              // width / height, null = free
    var cropAngle: Float = 0f                 // degrees, picture under the frame
        set(v) { field = v; cropRect?.let { holdCrop(it) }; invalidate() }

    var onStrokeEnd: (() -> Unit)? = null
    var onLayerSelected: ((Int) -> Unit)? = null
    var onPLayerSelected: ((Int) -> Unit)? = null
    var onCropChanged: (() -> Unit)? = null
    var onMoveChanged: (() -> Unit)? = null
    /** A gesture is about to change the document: remember it now. */
    var onEditStart: (() -> Unit)? = null
    /** The gesture ended; [changed] is false when nothing moved after all. */
    var onEditEnd: ((changed: Boolean) -> Unit)? = null
    var onLayerTransform: (() -> Unit)? = null
    /** Time the last full frame took, for the bench. */
    var lastFrameMs = 0L; private set

    // ---------- view transform: view = image * vk + (vx, vy) ----------

    private var vk = 1f; private var vx = 0f; private var vy = 0f
    private var fitK = 1f

    private fun fitView() {
        val b = image ?: return
        if (width == 0 || height == 0) return
        // Crop handles need air around the picture.
        val pad = if (mode == EditMode.CROP) context.dpf(22f) else 0f
        fitK = min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height)
        vk = fitK; vx = (width - b.width * vk) / 2; vy = (height - b.height * vk) / 2
    }

    val zoom: Float get() = if (fitK > 0) vk / fitK else 1f
    fun scaleNow(): Float = vk
    fun toImage(x: Float, y: Float): PointF = PointF((x - vx) / vk, (y - vy) / vk)
    fun toViewX(ix: Float): Float = vx + ix * vk
    fun toViewY(iy: Float): Float = vy + iy * vk

    fun zoomTo(k: Float, fx: Float, fy: Float) {
        val b = image ?: return
        val top = max(fitK * 1.0f, context.resources.displayMetrics.density * 6f)
        val nk = k.coerceIn(fitK, top)
        val p = toImage(fx, fy)
        vk = nk; vx = fx - p.x * vk; vy = fy - p.y * vk
        bound(b)
        refresh(live = true)
    }

    private fun bound(b: Bitmap) {
        val w = b.width * vk; val h = b.height * vk
        vx = if (w <= width) (width - w) / 2 else vx.coerceIn(width - w, 0f)
        vy = if (h <= height) (height - h) / 2 else vy.coerceIn(height - h, 0f)
    }

    fun resetZoom() { fitView(); refresh() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); fitView(); refresh() }

    // ---------- rendering ----------

    private class Frame(val bmp: Bitmap, val k: Float, val x: Float, val y: Float)
    private var frame: Frame? = null
    private val ui = Handler(Looper.getMainLooper())
    private val painter = Executors.newSingleThreadExecutor()
    private var busy = false
    private var again = false; private var againLive = false
    private var fullMs = 0L
    private val settle = Runnable { refresh(false) }

    /** The document as the current tool wants it shown. Text is drawn on top by this view. */
    fun scene(): Scene? {
        val b = image ?: return null
        val snap = pLayers.map { it.snap() }
        return when (mode) {
            EditMode.CUTOUT -> Scene(b, snap, emptyList(), alphaMask, alphaVersion)
            EditMode.MOVE -> Scene(b, snap, emptyList(), null, 0, moveMatrix(b), moveGround)
            EditMode.MASK -> Scene(b, snap, wash = if (maskWash) pLayers.getOrNull(selectedPLayer)?.id ?: 0L else 0L)
            else -> Scene(b, snap, standIn = standIn)
        }
    }

    fun moveMatrix(b: Bitmap): Matrix = Matrix().apply {
        setTranslate(-b.width / 2f, -b.height / 2f); postScale(moveScale, moveScale); postRotate(moveRot)
        postTranslate(b.width / 2f + moveDx, b.height / 2f + moveDy)
    }

    /** Draw again. While a finger is moving ([live]) a slow phone gets half the pixels, and the full frame when it rests. */
    fun refresh(live: Boolean = false) {
        invalidate()
        if (image == null || width == 0) return
        ui.removeCallbacks(settle)
        if (live) ui.postDelayed(settle, 130)
        if (busy) { again = true; againLive = live; return }
        if (painter.isShutdown) return
        val s = scene() ?: return
        val q = if (live && fullMs > 28) (if (fullMs > 110) 0.36f else 0.55f) else 1f
        val w = max(1, (width * q).toInt()); val h = max(1, (height * q).toInt())
        val k = vk * q; val x = vx * q; val y = vy * q
        val k0 = vk; val x0 = vx; val y0 = vy
        busy = true
        painter.execute {
            val t = SystemClock.elapsedRealtime()
            val out = try { Compositor.view(s, k, x, y, w, h) } catch (e: Throwable) { null }
            val ms = SystemClock.elapsedRealtime() - t
            ui.post {
                busy = false
                if (q == 1f) { fullMs = ms; lastFrameMs = ms }
                if (out != null && s.base.width == image?.width && s.base.height == image?.height) frame = Frame(out, k0, x0, y0)
                invalidate()
                if (again) { again = false; refresh(againLive) }
            }
        }
    }

    /** True when the frame on screen shows the document as it is now. For tests and captures. */
    val isSettled: Boolean get() = !busy && !again && frame != null

    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); ui.removeCallbacks(settle); painter.shutdown() }

    private val filter = Paint(Paint.FILTER_BITMAP_FLAG)
    private val nearest = Paint()

    private fun picRect(): RectF { val b = image ?: return RectF(); return RectF(vx, vy, vx + b.width * vk, vy + b.height * vk) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val b = image ?: return
        if (showOriginal) {
            val o = original ?: b
            // The original keeps its own shape, whatever was cropped since.
            val s = min(width / o.width.toFloat(), height / o.height.toFloat())
            val w = o.width * s; val h = o.height * s
            canvas.drawBitmap(Mips.forScale(o, s), null, RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2), filter)
            return
        }
        val r = picRect()
        canvas.save()
        if (mode == EditMode.CROP && cropAngle != 0f) canvas.rotate(cropAngle, r.centerX(), r.centerY())
        if (b.hasAlpha() || mode == EditMode.CUTOUT || mode == EditMode.MOVE) { canvas.save(); canvas.clipRect(r); canvas.drawRect(r, checker); canvas.restore() }
        frame?.let { f ->
            // Drawn where it belongs now, even if the view moved since it was made.
            val m = vk / f.k
            val fw = width * m; val fh = height * m
            val fx = vx - f.x * m; val fy = vy - f.y * m
            canvas.save(); canvas.clipRect(r)
            canvas.drawBitmap(f.bmp, null, RectF(fx, fy, fx + fw, fy + fh), if (vk > 3f * context.resources.displayMetrics.density && m == 1f) nearest else filter)
            canvas.restore()
        } ?: canvas.drawBitmap(Mips.forScale(b, min(vk, 2000f / max(b.width, b.height))), null, r, filter)
        canvas.save()
        canvas.clipRect(r); canvas.translate(vx, vy); canvas.scale(vk, vk)
        for (t in layers) Texts.draw(canvas, t, b.width, b.height)
        canvas.restore()
        canvas.restore()

        when (mode) {
            EditMode.LAYERS -> drawLayerFrame(canvas)
            EditMode.REMOVE -> mask?.let { canvas.drawBitmap(it, null, r, tint(Pal.maskRed, 130)) }
            EditMode.TAP -> {
                selectMask?.let { sm -> canvas.drawBitmap(selTint(sm), null, r, filter) }
                for ((p, keep) in taps) drawTap(canvas, toViewX(p.x), toViewY(p.y), keep)
            }
            EditMode.TEXT -> drawTextFrame(canvas)
            EditMode.CROP -> drawCrop(canvas)
            EditMode.MASK -> { if (maskHand == 0) drawHandles(canvas) else if (maskHand == 3) for ((p, keep) in taps) drawTap(canvas, toViewX(p.x), toViewY(p.y), keep) }
            else -> {}
        }
        if (mode == EditMode.REMOVE && copying) (copyShift?.let { o -> brushAt?.let { PointF(it.x + o.x, it.y + o.y) } } ?: copyFrom)?.let { q -> val x = toViewX(q.x); val y = toViewY(q.y); val n = context.dpf(9f)
            for (pass in 0..1) { line.pathEffect = null; line.color = if (pass == 0) 0x99000000.toInt() else Pal.accentBright; line.strokeWidth = context.dpf(if (pass == 0) 3.2f else 1.6f); canvas.drawLine(x - n, y, x + n, y, line); canvas.drawLine(x, y - n, x, y + n, line); canvas.drawCircle(x, y, brushRadiusImg * vk, line) } }
        brushAt?.let { p ->
            line.color = Pal.accentBright; line.strokeWidth = context.dpf(1.5f); line.pathEffect = null
            val rad = brushRadiusImg * brushWide * vk
            canvas.drawCircle(toViewX(p.x), toViewY(p.y), rad, line)
            if (brushSoft > 0.05f && mode != EditMode.REMOVE) { line.alpha = 110; line.strokeWidth = context.dpf(1f); canvas.drawCircle(toViewX(p.x), toViewY(p.y), rad * (1 - brushSoft), line); line.alpha = 255 }
            if (stroker != null || strokeWait != null) drawLoupe(canvas, p)
        }
        if (guideX != null || guideY != null) {
            line.color = Pal.accent; line.strokeWidth = context.dpf(1f); line.pathEffect = null
            guideX?.let { canvas.drawLine(toViewX(it), r.top, toViewX(it), r.bottom, line) }
            guideY?.let { canvas.drawLine(r.left, toViewY(it), r.right, toViewY(it), line) }
        }
    }

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun tint(c: Int, a: Int) = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = PorterDuffColorFilter(c, PorterDuff.Mode.SRC_IN); alpha = a }

    private var selSrc: Bitmap? = null; private var selBmp: Bitmap? = null
    /** The selection is stored white on black; on screen it is a wash of gold over what is selected. */
    private fun selTint(m: Bitmap): Bitmap {
        if (selSrc === m) return selBmp!!
        val s = Mips.fit(m, 1024); val p = IntArray(s.width * s.height); s.getPixels(p, 0, s.width, 0, 0, s.width, s.height)
        // What is not selected goes dark; what is keeps its own colours and gets a gold edge.
        val dark = Pal.bgDeep and 0xFFFFFF; val gold = Pal.accentBright and 0xFFFFFF
        for (i in p.indices) { val v = p[i] and 255; val rim = 4 * v * (255 - v) / 255
            p[i] = if (rim > 150) (rim.coerceAtMost(255) shl 24) or gold else ((255 - v) * 165 / 255 shl 24) or dark }
        return Bitmap.createBitmap(p, s.width, s.height, Bitmap.Config.ARGB_8888).also { selSrc = m; selBmp = it }
    }

    private fun drawTap(c: Canvas, x: Float, y: Float, keep: Boolean) {
        solid.color = if (keep) Pal.accent else Pal.danger; c.drawCircle(x, y, context.dpf(9f), solid)
        line.color = Pal.bgDeep; line.strokeWidth = context.dpf(2f); line.pathEffect = null
        val d = context.dpf(4f); c.drawLine(x - d, y, x + d, y, line); if (keep) c.drawLine(x, y - d, x, y + d, line)
    }

    private val checker: Paint by lazy {
        val z = context.dp(8); val cb = Bitmap.createBitmap(z * 2, z * 2, Bitmap.Config.ARGB_8888); val cc = Canvas(cb)
        cc.drawColor(Color.parseColor("#1C1C21")); val p = Paint().apply { color = Color.parseColor("#2A2A30") }
        cc.drawRect(0f, 0f, z.toFloat(), z.toFloat(), p); cc.drawRect(z.toFloat(), z.toFloat(), z * 2f, z * 2f, p)
        Paint().apply { shader = BitmapShader(cb, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
    }

    private fun knob(c: Canvas, x: Float, y: Float) {
        solid.color = Pal.accent; c.drawCircle(x, y, context.dpf(10f), solid)
        solid.color = Pal.bgDeep; c.drawCircle(x, y, context.dpf(4f), solid)
    }

    private fun drawLayerFrame(canvas: Canvas) {
        val l = pLayers.getOrNull(selectedPLayer) ?: return
        if (l.kind != Kind.PHOTO || layerBrush != 0) return
        val w = l.lw.toFloat(); val h = l.lh.toFloat()
        val q = listOf(l.toBase(0f, 0f), l.toBase(w, 0f), l.toBase(w, h), l.toBase(0f, h))
        for (o in together(l)) if (o !== l) { line.color = Pal.accent; line.alpha = 150; line.strokeWidth = context.dpf(1f); line.pathEffect = null; val c = listOf(o.toBase(0f, 0f), o.toBase(o.lw.toFloat(), 0f), o.toBase(o.lw.toFloat(), o.lh.toFloat()), o.toBase(0f, o.lh.toFloat())); for (i in c.indices) { val a = c[i]; val b = c[(i + 1) % 4]; canvas.drawLine(toViewX(a.x), toViewY(a.y), toViewX(b.x), toViewY(b.y), line) }; line.alpha = 255 }
        line.color = if (l.locked) Pal.textDisabled else Pal.accent; line.strokeWidth = context.dpf(1.2f)
        line.pathEffect = DashPathEffect(floatArrayOf(9f, 7f), 0f)
        for (i in q.indices) { val a = q[i]; val b = q[(i + 1) % 4]; canvas.drawLine(toViewX(a.x), toViewY(a.y), toViewX(b.x), toViewY(b.y), line) }
        line.pathEffect = null
        if (!l.locked) l.handlePoint().let { knob(canvas, toViewX(it.x), toViewY(it.y)) }
    }

    private fun drawTextFrame(canvas: Canvas) {
        val b = image ?: return
        val t = layers.getOrNull(selectedLayer) ?: return
        val r = Texts.box(t, b.width, b.height)
        val v = RectF(toViewX(r.left), toViewY(r.top), toViewX(r.right), toViewY(r.bottom)).apply { inset(-context.dpf(8f), -context.dpf(5f)) }
        canvas.save(); canvas.rotate(t.rotation, v.centerX(), v.centerY())
        line.color = Pal.accent; line.strokeWidth = context.dpf(1f); line.pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
        canvas.drawRect(v, line); line.pathEffect = null
        canvas.restore()
    }

    private fun drawCrop(canvas: Canvas) {
        val r = cropRect ?: return
        val v = RectF(toViewX(r.left), toViewY(r.top), toViewX(r.right), toViewY(r.bottom))
        solid.color = 0xB8000000.toInt()
        canvas.drawRect(0f, 0f, width.toFloat(), v.top, solid); canvas.drawRect(0f, v.bottom, width.toFloat(), height.toFloat(), solid)
        canvas.drawRect(0f, v.top, v.left, v.bottom, solid); canvas.drawRect(v.right, v.top, width.toFloat(), v.bottom, solid)
        line.pathEffect = null; line.color = 0x55FFFFFF; line.strokeWidth = context.dpf(0.7f)
        // Thirds at rest; a finer grid while straightening, to hold against a horizon.
        val n = if (cropAngle != 0f) 6 else 3
        for (i in 1 until n) { val x = v.left + v.width() * i / n; val y = v.top + v.height() * i / n
            canvas.drawLine(x, v.top, x, v.bottom, line); canvas.drawLine(v.left, y, v.right, y, line) }
        line.color = Pal.accentBright; line.strokeWidth = context.dpf(1.5f); canvas.drawRect(v, line)
        line.strokeWidth = context.dpf(4f); val a = context.dpf(18f)
        for ((x, sx) in listOf(v.left to 1f, v.right to -1f)) for ((y, sy) in listOf(v.top to 1f, v.bottom to -1f)) {
            canvas.drawLine(x - sx * context.dpf(2f), y, x + sx * a, y, line); canvas.drawLine(x, y - sy * context.dpf(2f), x, y + sy * a, line) }
        canvas.drawLine(v.centerX() - a / 2, v.top, v.centerX() + a / 2, v.top, line); canvas.drawLine(v.centerX() - a / 2, v.bottom, v.centerX() + a / 2, v.bottom, line)
        canvas.drawLine(v.left, v.centerY() - a / 2, v.left, v.centerY() + a / 2, line); canvas.drawLine(v.right, v.centerY() - a / 2, v.right, v.centerY() + a / 2, line)
    }

    // ---------- masks ----------

    private fun maskFactor(b: Bitmap) = min(1f, PLayer.MASK_MAX / max(b.width, b.height).toFloat())

    fun ensureMask(): Bitmap {
        val b = image!!; val k = maskFactor(b)
        return mask ?: Bitmap.createBitmap(max(1, (b.width * k).toInt()), max(1, (b.height * k).toInt()), Bitmap.Config.ARGB_8888).also { mask = it }
    }

    fun ensureAlphaMask(): Bitmap {
        val b = image!!; val k = maskFactor(b)
        return alphaMask ?: Bitmap.createBitmap(max(1, (b.width * k).toInt()), max(1, (b.height * k).toInt()), Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.WHITE) }.also { alphaMask = it }
    }

    fun setCut(m: Bitmap?) { alphaMask = m; alphaVersion++; refresh() }

    fun clearMask() { mask = null; invalidate() }
    fun maskHasPaint(): Boolean {
        val m = mask ?: return false; val b = image ?: return false
        Mips.forget(m)                       // the brush has changed it since
        return Imaging.paintBounds(b, m) != null
    }

    /** The full-size picture with everything on it. */
    fun flatten(): Bitmap = Compositor.full(Scene(image!!, pLayers.map { it.snap() }, layers.map { it.copy() }))

    // ---------- touch ----------

    private var pinch = false
    private var pinchLayer = false
    private var pd0 = 1f; private var pa0 = 0f; private var pmx = 0f; private var pmy = 0f
    private var pk0 = 1f; private var pr0 = 0f
    private var downX = 0f; private var downY = 0f; private var downT = 0L
    private var dragging = false
    private var started = false                // onEditStart was sent for this gesture
    private var lastTapT = 0L
    private var brushAt: PointF? = null
    private var strokeLast: PointF? = null
    private var strokeWait: PointF? = null
    private var guideX: Float? = null; private var guideY: Float? = null
    private var grab = 0
    private var dragFrom = PointF()
    private var rawX = 0f; private var rawY = 0f
    private val slop get() = context.dpf(6f)

    private val brushMode: Boolean
        get() = mode == EditMode.REMOVE || mode == EditMode.CUTOUT || (mode == EditMode.LAYERS && layerBrush != 0 && pLayers.getOrNull(selectedPLayer) != null) ||
            (mode == EditMode.MASK && (maskHand == 1 || maskHand == 2) && piece?.by?.painted == true)

    private fun start() { if (!started) { started = true; onEditStart?.invoke() } }
    private fun finish(changed: Boolean) { if (started) { started = false; onEditEnd?.invoke(changed) } }

    private fun isPen(e: MotionEvent, i: Int = 0) = e.getToolType(i) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER
    /** Side button held, or the eraser end: the brush does the opposite. */
    private fun isFlipped(e: MotionEvent) = e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER || e.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY) != 0
    /** This finger may only move the photo: a pen does the painting here. */
    private var panOnly = false

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = image ?: return false
        if (showOriginal) return true
        // Some Samsung phones number the actions differently while the pen's button is held.
        val act = when (e.actionMasked) { 211 -> MotionEvent.ACTION_DOWN; 212 -> MotionEvent.ACTION_UP; 213 -> MotionEvent.ACTION_MOVE; 214 -> MotionEvent.ACTION_CANCEL; else -> e.actionMasked }
        when (act) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                byPen = isPen(e); flipped = byPen && (isFlipped(e) || e.actionMasked == 211); panOnly = !byPen && penSeen && !fingerPaints && brushMode
                if (byPen) { if (!penSeen) { penSeen = true; onPenSeen?.invoke() }; requestUnbufferedDispatch(e) }
                downX = e.x; downY = e.y; downT = e.eventTime; dragging = false; pinch = false; started = false
                if (!panOnly) down(e, b)
            }
            // A palm that lands beside the pen is not a second finger.
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2 && mode != EditMode.CROP && !byPen && !isPen(e, 1)) beginPinch(e)
            MotionEvent.ACTION_MOVE -> if (pinch) { if (e.pointerCount >= 2) movePinch(e) } else if (!lifted) {
                if (!dragging && hypot(e.x - downX, e.y - downY) > (if (byPen) slop / 3 else slop)) dragging = true
                if (panOnly) { if (dragging) pan(e, b) } else move(e, b)
            }
            MotionEvent.ACTION_POINTER_UP -> if (pinch) { lifted = true; endPinch() }
            MotionEvent.ACTION_UP -> { if (!pinch && !lifted) { if (panOnly) tapZoom(e) else up(e, b) }; lifted = false; pinch = false; clean() }
            MotionEvent.ACTION_CANCEL -> { finish(true); lifted = false; pinch = false; clean() }
        }
        return true
    }

    /** The brush shows its size under a pen that is near the screen but not on it. */
    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (!brushMode || image == null) return super.onHoverEvent(e)
        if (isPen(e) && !penSeen) { penSeen = true; onPenSeen?.invoke() }
        brushWide = 1f; brushAt = if (e.actionMasked == MotionEvent.ACTION_HOVER_EXIT) null else toImage(e.x, e.y); invalidate(); return true
    }

    private fun tapZoom(e: MotionEvent) {
        if (dragging || e.eventTime - downT >= 350) return
        if (e.eventTime - lastTapT < 300) { if (zoom > 1.05f) resetZoom() else zoomTo(max(1f, fitK * 2.6f), e.x, e.y); refresh(); lastTapT = 0 } else lastTapT = e.eventTime
    }
    private var lifted = false

    private fun clean() { guideX = null; guideY = null; brushAt = null; strokeLast = null; strokeWait = null; stroker = null; strokeOn = null; held = null; brushWide = 1f; grab = 0; invalidate() }

    private fun beginPinch(e: MotionEvent) {
        // The first finger had not painted yet: it was the start of a pinch, not a stroke.
        strokeWait = null; brushAt = null
        if (strokeLast != null) { strokeLast = null; stroker = null; onStrokeEnd?.invoke(); finish(true) }; if (grab != 0 && mode == EditMode.MASK) { grab = 0; finish(true) }
        pinch = true
        val x0 = e.getX(0); val y0 = e.getY(0); val x1 = e.getX(1); val y1 = e.getY(1)
        pd0 = max(hypot(x1 - x0, y1 - y0), 1f); pa0 = atan2(y1 - y0, x1 - x0); pmx = (x0 + x1) / 2; pmy = (y0 + y1) / 2
        val l = pLayers.getOrNull(selectedPLayer)
        val c = toImage(pmx, pmy)
        pinchLayer = mode == EditMode.LAYERS && layerBrush == 0 && l != null && !l.locked && l.hit(c.x, c.y)
        if (pinchLayer) { start(); pk0 = l!!.scale; pr0 = l.rotation } else if (mode == EditMode.MOVE) { pk0 = moveScale; pr0 = moveRot }
        else pk0 = vk
    }

    private fun movePinch(e: MotionEvent) {
        val x0 = e.getX(0); val y0 = e.getY(0); val x1 = e.getX(1); val y1 = e.getY(1)
        val d = max(hypot(x1 - x0, y1 - y0), 1f); val mx = (x0 + x1) / 2; val my = (y0 + y1) / 2
        var turn = Math.toDegrees((atan2(y1 - y0, x1 - x0) - pa0).toDouble()).toFloat()
        if (turn > 180) turn -= 360; if (turn < -180) turn += 360
        if (pinchLayer) {
            val l = pLayers[selectedPLayer]
            val k = (pk0 * d / pd0).coerceIn(0.02f, 20f) / l.scale
            carry(together(l).ifEmpty { listOf(l) }, (mx - pmx) / vk, (my - pmy) / vk, k, catchAngle(pr0 + turn) - l.rotation, l.cx, l.cy)
            pmx = mx; pmy = my; refresh(true)
        } else if (mode == EditMode.MOVE) {
            moveScale = (pk0 * d / pd0).coerceIn(0.1f, 6f); moveRot = catchAngle(pr0 + turn)
            moveDx += (mx - pmx) / vk; moveDy += (my - pmy) / vk
            pmx = mx; pmy = my; refresh(true)
        } else {
            vx += mx - pmx; vy += my - pmy; pmx = mx; pmy = my
            zoomTo(pk0 * d / pd0, mx, my)
        }
    }

    private fun endPinch() { if (pinchLayer) { finish(true); onLayerTransform?.invoke() } else if (mode == EditMode.MOVE) onMoveChanged?.invoke(); refresh() }

    /** Level and upright have a small pull, so a straight layer is easy to get back to. */
    private var caught: Int? = null
    private fun catchAngle(a0: Float): Float {
        var a = a0 % 360f; if (a > 180) a -= 360; if (a < -180) a += 360
        for (s in intArrayOf(-180, -135, -90, -45, 0, 45, 90, 135, 180)) if (abs(a - s) < (if (s % 90 == 0) 3f else 1.8f)) { if (caught != s) { caught = s; performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }; return s.toFloat() }
        caught = null
        return a
    }

    // --- brush ---

    private var stroker: Stroker? = null
    /** Where the stroke lands: the plate it started on, or the picture its pixels are copied to. */
    private var strokeOn: Bitmap? = null
    private var strokeW = 1; private var strokeH = 1
    private var brushWide = 1f
    private var byPen = false; private var flipped = false

    /** Pressure widens the line and a leaning pen paints broader, as a pencil does. A finger always paints full. */
    private fun pen(pressure: Float, tilt: Float): Float = if (!byPen) 1f else (0.22f + 0.78f * pressure.coerceIn(0f, 1f).let { Math.sqrt(it.toDouble()).toFloat() }) * (1f + 0.7f * (tilt / 1.2f).coerceIn(0f, 1f).let { it * it })

    private fun strokeTo(p: PointF, b: Bitmap, wide: Float = 1f) {
        val k = stroker ?: return; val x: Float; val y: Float; val r: Float
        brushWide = wide
        when (mode) {
            EditMode.LAYERS, EditMode.MASK -> { val l = pLayers.getOrNull(selectedPLayer) ?: return; val q = l.toLocal(p.x, p.y); x = q.x / l.lw * strokeW; y = q.y / l.lh * strokeH; r = brushRadiusImg * wide / max(l.scale, 0.001f) * strokeW / l.lw }
            else -> { x = p.x / b.width * strokeW; y = p.y / b.height * strokeH; r = brushRadiusImg * wide * strokeW / b.width }
        }
        strokeLast = p
        val d = k.to(x, y, r, brushFlow / 255f) ?: return
        val on = strokeOn
        if (on != null) {
            val w = d[2] - d[0]; val h = d[3] - d[1]; val o = IntArray(w * h); val clear = mode == EditMode.REMOVE
            for (j in 0 until h) for (i in 0 until w) { val v = k.at(d[0] + i, d[1] + j); o[j * w + i] = if (clear) (v shl 24) or 0xFFFFFF else (255 shl 24) or (v * 0x010101) }
            on.setPixels(o, 0, w, d[0], d[1], w, h)
            if (mode == EditMode.LAYERS) pLayers[selectedPLayer].maskTouched() else alphaVersion++
        } else piece?.let { putPiece(it.with(plate = k.plate())) }
        if (mode == EditMode.REMOVE) invalidate() else refresh(true)
    }

    private fun beginStroke(p: PointF, b: Bitmap, wide: Float) {
        val from: Plate; val erase: Boolean
        when (mode) {
            EditMode.LAYERS -> { val l = pLayers[selectedPLayer]; start(); strokeOn = l.ownMask(); from = PLayer.plateOf(strokeOn!!); erase = (layerBrush == 1) != flipped }
            EditMode.CUTOUT -> { alphaMask = Imaging.copy(ensureAlphaMask()); strokeOn = alphaMask; from = PLayer.plateOf(strokeOn!!); erase = !brushRestore != flipped }
            EditMode.MASK -> { val q = piece ?: return; start(); strokeOn = null; from = q.plate ?: blankPlate(maskLayer!!); erase = (maskHand == 2) != flipped != q.invert }
            else -> { strokeOn = ensureMask(); val m = strokeOn!!; val o = IntArray(m.width); from = Plate.of(m.width, m.height) { y, v -> m.getPixels(o, 0, m.width, 0, y, m.width, 1); for (x in o.indices) v[x] = o[x] ushr 24 }; erase = flipped }
        }
        if (mode == EditMode.REMOVE && copying && copyShift == null) copyFrom?.let { copyShift = PointF(it.x - p.x, it.y - p.y) }
        strokeW = from.w; strokeH = from.h
        val hard = if (mode == EditMode.REMOVE) 1f else 1f - brushSoft
        stroker = Stroker(from, hard, erase, if (brushEdges && mode != EditMode.REMOVE) guideFor(b) else null)
        strokeTo(p, b, wide)
    }

    fun blankPlate(l: PLayer): Plate { val k = min(1f, 3072f / max(l.lw, l.lh)); return Plate(max(1, (l.lw * k).toInt()), max(1, (l.lh * k).toInt())) }

    private var guideKey = 0L; private var guide: Guide? = null
    /** The colors under the brush, in the mask's own space. */
    private fun guideFor(b: Bitmap): Guide {
        val l = if (mode == EditMode.LAYERS || mode == EditMode.MASK) pLayers.getOrNull(selectedPLayer) else null
        val key = System.identityHashCode(b) * 31L + (l?.let { (it.cx * 7 + it.cy * 13 + it.scale * 1000 + it.rotation).toBits() + it.id } ?: 0L)
        guide?.let { if (guideKey == key) return it }
        val lw = l?.lw ?: b.width; val lh = l?.lh ?: b.height; val k = min(1f, 1400f / max(lw, lh)); val w = max(1, (lw * k).toInt()); val h = max(1, (lh * k).toInt())
        val t = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val c = Canvas(t); c.scale(w / lw.toFloat(), h / lh.toFloat())
        if (l != null && l.kind == Kind.PHOTO) c.drawBitmap(Mips.forScale(l.bitmap, k), null, RectF(0f, 0f, lw.toFloat(), lh.toFloat()), filter)
        else { l?.let { c.concat(it.inverse()) }; c.drawBitmap(Mips.forScale(b, k * (l?.scale ?: 1f)), null, RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()), filter) }
        val p = IntArray(w * h); t.getPixels(p, 0, w, 0, 0, w, h)
        return Guide.of(p, w, h).also { guide = it; guideKey = key }
    }

    /** A magnified look at what the finger covers, in the corner away from it. */
    private fun drawLoupe(c: Canvas, p: PointF) {
        val f = frame ?: return; val x = toViewX(p.x); val y = toViewY(p.y); val rad = context.dpf(46f); val m = context.dpf(12f)
        val left = x > width / 2f || y > height * 0.55f; val cx = if (left) rad + m else width - rad - m; val cy = rad + m
        if (hypot(x - cx, y - cy) < rad * 1.9f && byPen) return
        val z = 2.4f; c.save(); clipPath.rewind(); clipPath.addCircle(cx, cy, rad, android.graphics.Path.Direction.CW); c.clipPath(clipPath); c.drawColor(Pal.bgDeep)
        c.translate(cx - x * z, cy - y * z); c.scale(z, z)
        val s = vk / f.k; c.drawBitmap(f.bmp, null, RectF(vx - f.x * s, vy - f.y * s, vx - f.x * s + width * s, vy - f.y * s + height * s), filter)
        if (mode == EditMode.REMOVE) mask?.let { c.drawBitmap(it, null, picRect(), tint(Pal.maskRed, 130)) }
        line.color = Pal.accentBright; line.strokeWidth = context.dpf(0.6f); line.pathEffect = null; c.drawCircle(x, y, brushRadiusImg * brushWide * vk, line)
        c.restore(); line.color = Pal.accent; line.strokeWidth = context.dpf(1.5f); c.drawCircle(cx, cy, rad, line)
    }
    private val clipPath = android.graphics.Path()

    // --- handles of a gradient ---

    private fun side(l: PLayer) = max(l.lw, l.lh).toFloat()
    private fun onView(l: PLayer, x: Float, y: Float): PointF { val q = l.toBase(x * side(l), y * side(l)); return PointF(toViewX(q.x), toViewY(q.y)) }
    private fun inPiece(l: PLayer, p: PointF): PointF { val q = l.toLocal(p.x, p.y); return PointF(q.x / side(l), q.y / side(l)) }

    /** The points to hold: for a linear gradient start, end, middle; for a radial one middle, width, height. */
    private fun knobs(l: PLayer, q: Part): List<PointF> = when {
        q.by == By.LAMP && q.p.size >= 5 -> listOf(onView(l, q.p[0], q.p[1]))
        q.by == By.LINEAR && q.p.size >= 4 -> listOf(onView(l, q.p[0], q.p[1]), onView(l, q.p[2], q.p[3]), onView(l, (q.p[0] + q.p[2]) / 2, (q.p[1] + q.p[3]) / 2))
        q.by == By.RADIAL && q.p.size >= 6 -> { val c = cos(q.p[4]); val s = sin(q.p[4]); listOf(onView(l, q.p[0], q.p[1]), onView(l, q.p[0] + c * q.p[2], q.p[1] + s * q.p[2]), onView(l, q.p[0] - s * q.p[3], q.p[1] + c * q.p[3])) }
        else -> emptyList()
    }

    private fun drawHandles(c: Canvas) {
        val l = maskLayer ?: return; val q = piece ?: return; val k = knobs(l, q); if (k.isEmpty()) return
        fun stroke(d: () -> Unit) { line.pathEffect = null; line.color = 0x99000000.toInt(); line.strokeWidth = context.dpf(3f); d(); line.color = Pal.accentBright; line.strokeWidth = context.dpf(1.3f); d() }
        if (q.by == By.LINEAR) {
            val dx = k[1].x - k[0].x; val dy = k[1].y - k[0].y; val n = max(1f, hypot(dx, dy)); val ux = -dy / n * 4000; val uy = dx / n * 4000
            c.save(); c.clipRect(picRect())
            for (p in k.take(2)) stroke { c.drawLine(p.x - ux, p.y - uy, p.x + ux, p.y + uy, line) }
            c.restore(); stroke { c.drawLine(k[0].x, k[0].y, k[1].x, k[1].y, line) }
            knob(c, k[0].x, k[0].y); solid.color = Pal.bgDeep; c.drawCircle(k[1].x, k[1].y, context.dpf(10f), solid); stroke { c.drawCircle(k[1].x, k[1].y, context.dpf(9f), line) }
            solid.color = Pal.accentBright; c.drawCircle(k[2].x, k[2].y, context.dpf(5f), solid)
        } else if (q.by == By.LAMP) {
            // A small sun, larger the closer it stands to the person.
            val x = k[0].x; val y = k[0].y; val n = context.dpf(8f + 5f * q.p[2]); for (i in 0 until 8) { val a = i * Math.PI.toFloat() / 4; stroke { c.drawLine(x + cos(a) * n * 1.45f, y + sin(a) * n * 1.45f, x + cos(a) * n * 1.95f, y + sin(a) * n * 1.95f, line) } }
            solid.color = Pal.bgDeep; c.drawCircle(x, y, n * 1.15f, solid); solid.color = Pal.accentBright; c.drawCircle(x, y, n, solid)
        } else {
            for (f in listOf(1f, 1f - q.p[5].coerceIn(0f, 1f))) if (f > 0.02f) stroke { clipPath.rewind(); val cc = cos(q.p[4]); val ss = sin(q.p[4])
                for (i in 0..72) { val t = i * Math.PI.toFloat() / 36; val a = cos(t) * q.p[2] * f; val b = sin(t) * q.p[3] * f; val p = onView(l, q.p[0] + a * cc - b * ss, q.p[1] + a * ss + b * cc); if (i == 0) clipPath.moveTo(p.x, p.y) else clipPath.lineTo(p.x, p.y) }
                if (f != 1f) line.pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f); c.drawPath(clipPath, line); line.pathEffect = null }
            solid.color = Pal.accentBright; c.drawCircle(k[0].x, k[0].y, context.dpf(6f), solid); knob(c, k[1].x, k[1].y); knob(c, k[2].x, k[2].y)
        }
    }

    private var held: Part? = null; private var heldAt = PointF()

    private fun maskGrab(e: MotionEvent) {
        val l = maskLayer ?: return; val q = piece ?: return; if (q.by != By.LINEAR && q.by != By.RADIAL && q.by != By.LAMP) return
        val k = knobs(l, q); val near = k.indices.minByOrNull { hypot(e.x - k[it].x, e.y - k[it].y) }
        heldAt = inPiece(l, toImage(e.x, e.y)); held = q
        grab = if (near != null && hypot(e.x - k[near].x, e.y - k[near].y) < context.dpf(30f)) near + 1
            // Anywhere on the line, or inside the oval, moves the whole thing. A piece not placed yet is drawn where the finger goes.
            else if (k.isEmpty()) 9 else if (q.by == By.RADIAL && hypot(((heldAt.x - q.p[0]) * cos(q.p[4]) + (heldAt.y - q.p[1]) * sin(q.p[4])) / q.p[2], ((heldAt.y - q.p[1]) * cos(q.p[4]) - (heldAt.x - q.p[0]) * sin(q.p[4])) / q.p[3]) < 1f) 1 else 0
    }

    private fun maskDrag(p0: PointF) {
        val l = maskLayer ?: return; val q = held ?: return; start(); val p = inPiece(l, p0); val o = q.p.copyOf()
        if (grab == 9) { putPiece(q.with(p = if (q.by == By.LINEAR) floatArrayOf(heldAt.x, heldAt.y, p.x, p.y) else floatArrayOf(heldAt.x, heldAt.y, max(0.01f, abs(p.x - heldAt.x)), max(0.01f, abs(p.y - heldAt.y)), 0f, 0.5f))); return }
        if (q.by == By.LINEAR) {
            if (grab == 3) { val dx = p.x - heldAt.x; val dy = p.y - heldAt.y; o[0] += dx; o[1] += dy; o[2] += dx; o[3] += dy }
            else { val i = (grab - 1) * 2; val j = 2 - i; var a = Math.toDegrees(atan2((p.y - o[j + 1]).toDouble(), (p.x - o[j]).toDouble())).toFloat(); val n = hypot(p.x - o[j], p.y - o[j + 1]); a = Math.toRadians(catchAngle(a).toDouble()).toFloat(); o[i] = o[j] + cos(a) * n; o[i + 1] = o[j + 1] + sin(a) * n }
        } else when (grab) {
            1 -> { o[0] += p.x - heldAt.x; o[1] += p.y - heldAt.y }
            2 -> { val dx = p.x - o[0]; val dy = p.y - o[1]; o[2] = max(0.01f, hypot(dx, dy)); o[4] = Math.toRadians(catchAngle(Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()).toDouble()).toFloat() }
            3 -> { val dx = p.x - o[0]; val dy = p.y - o[1]; o[3] = max(0.01f, abs(dy * cos(o[4]) - dx * sin(o[4]))) }
        }
        putPiece(q.with(p = o)); if (q.by == By.LAMP) onLampMoved?.invoke()
    }

    // --- one finger ---

    private fun down(e: MotionEvent, b: Bitmap) {
        val p = toImage(e.x, e.y)
        if (pickOnce != null) { grab = 0; return }
        if (brushMode) { strokeWait = p; brushAt = p; invalidate(); return }
        when (mode) {
            EditMode.MASK -> maskGrab(e)
            EditMode.CROP -> grab = cropGrab(e.x, e.y).also { rawX = p.x; rawY = p.y }
            EditMode.LAYERS -> {
                val l = pLayers.getOrNull(selectedPLayer)
                grab = 0
                if (l != null && l.kind == Kind.PHOTO && !l.locked) {
                    val h = l.handlePoint()
                    if (hypot(e.x - toViewX(h.x), e.y - toViewY(h.y)) < context.dpf(28f)) {
                        grab = 2; val cx = toViewX(l.cx); val cy = toViewY(l.cy)
                        pd0 = max(hypot(e.x - cx, e.y - cy), 1f); pa0 = atan2(e.y - cy, e.x - cx); pk0 = l.scale; pr0 = l.rotation
                        return
                    }
                    if (l.hit(p.x, p.y)) { grab = 1; dragFrom = PointF(l.cx - p.x, l.cy - p.y); return }
                }
                val i = pick(p)
                if (i >= 0) { selectedPLayer = i; picked.clear(); onPLayerSelected?.invoke(i); val n = pLayers[i]
                    if (!n.locked) { grab = 1; dragFrom = PointF(n.cx - p.x, n.cy - p.y) }; invalidate() }
            }
            EditMode.TEXT -> {
                val i = layers.indices.reversed().firstOrNull { Texts.hit(layers[it], p.x, p.y, b.width, b.height, context.dpf(12f) / vk) } ?: -1
                if (i >= 0) { grab = 1; val t = layers[i]; dragFrom = PointF(t.nx * b.width - p.x, t.ny * b.height - p.y)
                    if (selectedLayer != i) { selectedLayer = i; onLayerSelected?.invoke(i) }; invalidate() }
            }
            else -> {}
        }
    }

    /** The topmost photo under the finger, judged by its visible pixels, not its box. */
    private fun pick(p: PointF): Int {
        for (i in pLayers.indices.reversed()) {
            val l = pLayers[i]
            if (!l.visible || l.kind != Kind.PHOTO || !l.hit(p.x, p.y)) continue
            val q = l.toLocal(p.x, p.y)
            val m = l.alphaMask
            val shown = m == null || (m.getPixel((q.x / l.lw * m.width).toInt().coerceIn(0, m.width - 1), (q.y / l.lh * m.height).toInt().coerceIn(0, m.height - 1)) and 255) > 24
            if (shown && l.bitmap.getPixel(q.x.toInt().coerceIn(0, l.lw - 1), q.y.toInt().coerceIn(0, l.lh - 1)) ushr 24 > 24) return i
        }
        return -1
    }

    private fun move(e: MotionEvent, b: Bitmap) {
        val p = toImage(e.x, e.y)
        if (pickOnce != null) return
        if (brushMode) {
            brushAt = p
            // A pen cannot be the start of a pinch, so it paints at once.
            strokeWait?.let { w -> if (byPen || dragging || e.eventTime - downT > 90) { beginStroke(w, b, pen(e.pressure, e.getAxisValue(MotionEvent.AXIS_TILT))); strokeWait = null } }
            if (stroker != null) {
                // Every point the screen sampled, so a fast stroke stays round.
                for (h in 0 until e.historySize) strokeTo(toImage(e.getHistoricalX(h), e.getHistoricalY(h)), b, pen(e.getHistoricalPressure(h), e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, h)))
                strokeTo(p, b, pen(e.pressure, e.getAxisValue(MotionEvent.AXIS_TILT)))
            }
            invalidate(); return
        }
        if (!dragging) return
        when (mode) {
            EditMode.MASK -> if (grab != 0) maskDrag(p) else pan(e, b)
            EditMode.CROP -> if (grab != 0) dragCrop(p, b)
            EditMode.MOVE -> { moveDx += (e.x - downX) / vk; moveDy += (e.y - downY) / vk; downX = e.x; downY = e.y; refresh(true) }
            EditMode.LAYERS -> {
                val l = pLayers.getOrNull(selectedPLayer)
                if (l != null && grab == 1) {
                    start()
                    val set = together(l).ifEmpty { listOf(l) }; val (dx, dy) = snapMove(set, p.x + dragFrom.x - l.cx, p.y + dragFrom.y - l.cy, b); carry(set, dx, dy)
                    refresh(true)
                } else if (l != null && grab == 2) {
                    start()
                    val cx = toViewX(l.cx); val cy = toViewY(l.cy)
                    val k = (pk0 * hypot(e.x - cx, e.y - cy) / pd0).coerceIn(0.02f, 20f) / l.scale; val turn = catchAngle(pr0 + Math.toDegrees((atan2(e.y - cy, e.x - cx) - pa0).toDouble()).toFloat()) - l.rotation
                    carry(together(l).ifEmpty { listOf(l) }, 0f, 0f, k, turn, l.cx, l.cy)
                    refresh(true)
                } else pan(e, b)
            }
            EditMode.TEXT -> if (grab == 1) {
                start()
                val t = layers[selectedLayer]
                t.nx = near(p.x + dragFrom.x, b.width.toFloat(), true).div(b.width).coerceIn(0f, 1f)
                t.ny = ((p.y + dragFrom.y) / b.height).coerceIn(0f, 1f)
                invalidate()
            } else pan(e, b)
            else -> pan(e, b)
        }
    }

    private fun pan(e: MotionEvent, b: Bitmap) {
        if (zoom <= 1.001f) return
        vx += e.x - downX; vy += e.y - downY; downX = e.x; downY = e.y
        bound(b); refresh(true)
    }

    private fun up(e: MotionEvent, b: Bitmap) {
        val p = toImage(e.x, e.y)
        if (brushMode && pickOnce == null) {
            strokeWait?.let { beginStroke(it, b, pen(max(e.pressure, 0.3f), e.getAxisValue(MotionEvent.AXIS_TILT))) }
            stroker = null; onStrokeEnd?.invoke(); finish(true)
            if (mode == EditMode.MASK) onPieceChanged?.invoke()
            if (mode != EditMode.REMOVE) refresh()
            return
        }
        val tap = !dragging && e.eventTime - downT < 350
        if (tap && pickOnce != null) { if (p.x >= 0f && p.y >= 0f && p.x < b.width && p.y < b.height) { val f = pickOnce!!; pickOnce = null; finish(true); f(p) }; return }
        if (mode == EditMode.MASK && started) { finish(true); onPieceChanged?.invoke(); refresh(); return }
        if (tap && (mode == EditMode.TAP || (mode == EditMode.MASK && (maskHand == 3 || piece?.by == By.COLOR || piece?.by == By.LIGHT || piece?.by == By.DISTANCE)))) {
            // A tap on the empty band around the photo selects nothing.
            if (p.x >= 0f && p.y >= 0f && p.x < b.width && p.y < b.height) onTapPoint?.invoke(p)
            return
        }
        if (tap && (mode == EditMode.VIEW || mode == EditMode.LAYERS || mode == EditMode.TEXT || mode == EditMode.MASK) && e.eventTime - lastTapT < 300) {
            if (zoom > 1.05f) resetZoom() else zoomTo(max(1f, fitK * 2.6f), e.x, e.y)
            refresh(); lastTapT = 0; return
        }
        if (tap) lastTapT = e.eventTime
        if (tap && mode == EditMode.LAYERS && grab == 0 && pick(p) < 0 && selectedPLayer >= 0 && pLayers.getOrNull(selectedPLayer)?.kind == Kind.PHOTO) {
            selectedPLayer = -1; onPLayerSelected?.invoke(-1)
        }
        when (mode) {
            EditMode.CROP -> if (grab != 0) onCropChanged?.invoke()
            EditMode.MOVE -> onMoveChanged?.invoke()
            EditMode.LAYERS -> if (grab != 0) { finish(dragging); onLayerTransform?.invoke() }
            EditMode.TEXT -> finish(dragging)
            else -> {}
        }
        refresh()
    }

    /** Pull to the picture's middle and edges, with a line and a tick of the motor when it catches. */
    /** Edges and middle of what moves are caught by the photo's edges and middle, and by the other layers'. */
    private fun snapMove(set: List<PLayer>, dx: Float, dy: Float, b: Bitmap): Pair<Float, Float> {
        val f = set.map { it.frame() }.reduce { x, y -> x.and(y) }; val rest = pLayers.filter { it.kind == Kind.PHOTO && it.visible && it !in set }.map { it.frame() }; val reach = context.dpf(7f) / vk
        val xs = (listOf(0f, b.width / 2f, b.width.toFloat()) + rest.flatMap { listOf(it.l, it.cx, it.r) }).toFloatArray(); val ys = (listOf(0f, b.height / 2f, b.height.toFloat()) + rest.flatMap { listOf(it.t, it.cy, it.b) }).toFloatArray()
        val x = Placing.catch(floatArrayOf(f.l + dx, f.cx + dx, f.r + dx), xs, reach); val y = Placing.catch(floatArrayOf(f.t + dy, f.cy + dy, f.b + dy), ys, reach)
        hold(true, x?.second); hold(false, y?.second); return dx + (x?.first ?: 0f) to dy + (y?.first ?: 0f)
    }

    private fun near(v: Float, size: Float, x: Boolean): Float =
        if (abs(v - size / 2) < context.dpf(7f) / vk) { hold(x, size / 2); size / 2 } else { hold(x, null); v }

    private fun hold(x: Boolean, g: Float?) {
        val was = if (x) guideX else guideY
        if (g != null && was != g) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (x) guideX = g else guideY = g
    }

    // ---------- crop ----------

    // Handles: 1 inside, then bits 2 left, 4 right, 8 top, 16 bottom.
    private fun cropGrab(x: Float, y: Float): Int {
        val r = cropRect ?: return 0
        val l = toViewX(r.left); val t = toViewY(r.top); val rr = toViewX(r.right); val bb = toViewY(r.bottom)
        val z = min(context.dpf(26f), max(min(rr - l, bb - t) / 3, context.dpf(12f)))
        var g = 0
        if (y > t - z && y < bb + z) { if (abs(x - l) < z) g = g or 2 else if (abs(x - rr) < z) g = g or 4 }
        if (x > l - z && x < rr + z) { if (abs(y - t) < z) g = g or 8 else if (abs(y - bb) < z) g = g or 16 }
        return if (g != 0) g else if (x > l && x < rr && y > t && y < bb) 1 else 0
    }

    private fun dragCrop(p: PointF, b: Bitmap) {
        val r = cropRect ?: return
        val dx = p.x - rawX; val dy = p.y - rawY
        rawX = p.x; rawY = p.y
        val was = RectF(r)
        val least = max(32f, max(b.width, b.height) * 0.02f)
        if (grab == 1) r.offset(dx, dy) else {
            if (grab and 2 != 0) r.left = min(r.left + dx, r.right - least)
            if (grab and 4 != 0) r.right = max(r.right + dx, r.left + least)
            if (grab and 8 != 0) r.top = min(r.top + dy, r.bottom - least)
            if (grab and 16 != 0) r.bottom = max(r.bottom + dy, r.top + least)
            cropRatio?.let { q ->
                val side = grab and 6 != 0; val vert = grab and 24 != 0
                if (side) {
                    val h = r.width() / q
                    if (!vert) { val c = r.centerY(); r.top = c - h / 2; r.bottom = c + h / 2 }
                    else if (grab and 8 != 0) r.top = r.bottom - h else r.bottom = r.top + h
                } else { val w = r.height() * q; val c = r.centerX(); r.left = c - w / 2; r.right = c + w / 2 }
            }
        }
        if (!cropInside(r)) {
            // Slide along the edge if one direction still works; otherwise stay.
            val now = RectF(r)
            if (grab == 1) {
                r.set(was); r.offset(dx, 0f); if (!cropInside(r)) { r.set(was); r.offset(0f, dy); if (!cropInside(r)) r.set(was) }
            } else {
                var lo = 0f; var hi = 1f
                repeat(8) { val m = (lo + hi) / 2
                    r.set(was.left + (now.left - was.left) * m, was.top + (now.top - was.top) * m, was.right + (now.right - was.right) * m, was.bottom + (now.bottom - was.bottom) * m)
                    if (cropInside(r)) lo = m else hi = m }
                r.set(was.left + (now.left - was.left) * lo, was.top + (now.top - was.top) * lo, was.right + (now.right - was.right) * lo, was.bottom + (now.bottom - was.bottom) * lo)
            }
        }
        invalidate()
    }

    private fun cropInside(r: RectF): Boolean {
        val b = image ?: return true
        val a = Math.toRadians(-cropAngle.toDouble()); val c = cos(a).toFloat(); val s = sin(a).toFloat()
        val cx = b.width / 2f; val cy = b.height / 2f
        for (x in floatArrayOf(r.left, r.right)) for (y in floatArrayOf(r.top, r.bottom)) {
            val dx = x - cx; val dy = y - cy
            val u = dx * c - dy * s + cx; val v = dx * s + dy * c + cy
            if (u < -0.6f || v < -0.6f || u > b.width + 0.6f || v > b.height + 0.6f) return false
        }
        return true
    }

    /** Keep the frame on the picture: shrink it about its centre until no corner is empty. */
    fun holdCrop(r: RectF) {
        val b = image ?: return
        if (cropInside(r)) return
        val cx = r.centerX(); val cy = r.centerY(); val w = r.width() / 2; val h = r.height() / 2
        fun at(k: Float, m: Float) { val x = cx + (b.width / 2f - cx) * m; val y = cy + (b.height / 2f - cy) * m; r.set(x - w * k, y - h * k, x + w * k, y + h * k) }
        var m = 0f
        while (m <= 1f) {
            var lo = 0f; var hi = 1f
            repeat(12) { val k = (lo + hi) / 2; at(k, m); if (cropInside(r)) lo = k else hi = k }
            if (lo > 0.35f || m >= 0.99f) { at(lo, m); return }
            m += 0.25f
        }
    }

    /** Frame of the chosen shape, as large as the picture allows. */
    fun frameTo(ratio: Float?) {
        val b = image ?: return
        cropRatio = ratio
        val r = cropRect ?: RectF()
        val q = ratio ?: (b.width / b.height.toFloat())
        var w = b.width.toFloat(); var h = w / q
        if (h > b.height) { h = b.height.toFloat(); w = h * q }
        r.set((b.width - w) / 2, (b.height - h) / 2, (b.width + w) / 2, (b.height + h) / 2)
        cropRect = r; holdCrop(r); invalidate()
    }
}
