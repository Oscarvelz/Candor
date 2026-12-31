package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import com.oscarvelz.candor.engine.Grade
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The editor's slider: name, track and value on one line, so a panel
 * holds five where it held two. The track fills from the resting value,
 * which has a small catch; a double tap goes back to it.
 */
class Slide(ctx: Context, private val label: String, private val lo: Int, private val hi: Int, value: Int, private val rest: Int = 0,
            private val colors: IntArray? = null, private val fmt: (Int) -> String = { if (lo < 0 && it > 0) "+$it" else "$it" }) : View(ctx) {
    var onStart: () -> Unit = {}
    var onLive: (Int) -> Unit = {}
    var onDone: (Int) -> Unit = {}
    var value: Int = value.coerceIn(lo, hi); private set

    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = ctx.resources.displayMetrics.scaledDensity * 13f; typeface = Type.ui }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = ctx.resources.displayMetrics.scaledDensity * 13f; typeface = Type.uiMedium; textAlign = Paint.Align.RIGHT; fontFeatureSettings = "tnum" }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var active = false; private var downX = 0f; private var downY = 0f; private var from = 0f; private var lastTap = 0L; private var x0 = 0f; private var x1 = 0f

    init { isFocusable = true; isClickable = true; contentDescription = "$label ${fmt(value)}" }

    fun show(v: Int) { value = v.coerceIn(lo, hi); contentDescription = "$label ${fmt(value)}"; invalidate() }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), context.dp(46))

    private fun toX(v: Float) = x0 + (v - lo) / (hi - lo) * (x1 - x0)

    override fun onDraw(c: Canvas) {
        val m = height / 2f
        val labelW = min(width * 0.31f, context.dpf(124f))
        x0 = labelW + context.dpf(10f); x1 = width - context.dpf(52f)
        text.color = if (value != rest) Pal.text else Pal.textSecondary
        val base = m - (text.ascent() + text.descent()) / 2
        c.drawText(android.text.TextUtils.ellipsize(label, android.text.TextPaint(text), labelW, android.text.TextUtils.TruncateAt.END).toString(), 0f, base, text)
        num.color = if (value != rest) Pal.accentBright else Pal.textDisabled
        c.drawText(fmt(value), width.toFloat(), base, num)
        val t = context.dpf(1.5f)
        if (colors != null) p.shader = LinearGradient(x0, 0f, x1, 0f, colors, null, Shader.TileMode.CLAMP) else p.color = Pal.trackOff
        c.drawRoundRect(x0, m - t, x1, m + t, t, t, p); p.shader = null
        val vx = toX(value.toFloat()); val rx = toX(rest.toFloat())
        if (colors == null) { p.color = Pal.accent; c.drawRoundRect(min(vx, rx), m - t, max(vx, rx), m + t, t, t, p) }
        if (rest > lo) { p.color = Pal.textDisabled; c.drawCircle(rx, m, context.dpf(2.2f), p) }
        p.color = if (active) Pal.accentBright else if (value != rest) Pal.accent else Pal.textSecondary
        c.drawCircle(vx, m, context.dpf(if (active) 10f else 8f), p)
        p.color = Pal.card; c.drawCircle(vx, m, context.dpf(3f), p)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; from = value.toFloat(); active = false; return true }
            MotionEvent.ACTION_MOVE -> {
                if (!active) {
                    val dx = abs(e.x - downX); val dy = abs(e.y - downY)
                    // A vertical move scrolls the panel; only a sideways one takes the slider.
                    if (dx < context.dpf(7f) || dx < dy * 1.2f) return true
                    parent?.requestDisallowInterceptTouchEvent(true); active = true; downX = e.x; onStart()
                }
                // Drags from where it is instead of jumping to the finger.
                var v = (from + (e.x - downX) / max(x1 - x0, 1f) * (hi - lo)).roundToInt().coerceIn(lo, hi)
                if (rest > lo && abs(v - rest) <= (hi - lo) / 80) v = rest
                if (v != value) { if (v == rest || v == lo || v == hi) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); show(v); onLive(v) }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (active) { active = false; onDone(value); invalidate() }
                else if (e.actionMasked == MotionEvent.ACTION_UP) {
                    if (e.eventTime - lastTap < 320 && value != rest) { onStart(); show(rest); onLive(rest); onDone(rest); lastTap = 0 } else lastTap = e.eventTime
                }
            }
        }
        return true
    }

    // Screen readers and keyboards can move it too.
    override fun onInitializeAccessibilityNodeInfo(i: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(i)
        i.className = "android.widget.SeekBar"
        i.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, lo.toFloat(), hi.toFloat(), value.toFloat())
        i.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD); i.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(a: Int, b: Bundle?): Boolean {
        val d = when (a) { AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1; AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1; else -> return super.performAccessibilityAction(a, b) }
        onStart(); show(value + d * max(1, (hi - lo) / 20)); onLive(value); onDone(value); return true
    }
}

/** Tone curve: drag a point, tap the line to add one, double tap a point to take it away. */
class CurveView(ctx: Context, private val points: MutableList<Grade.Pt>, private val ink: Int, private val hist: IntArray?) : View(ctx) {
    var onStart: () -> Unit = {}
    var onLive: (List<Grade.Pt>) -> Unit = {}
    var onDone: () -> Unit = {}
    private var sel = -1; private var moved = false; private var lastTap = 0L; private var lastSel = -1
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pad get() = context.dpf(12f)

    init { contentDescription = "Tone curve" }

    override fun onMeasure(w: Int, h: Int) { val ww = MeasureSpec.getSize(w); setMeasuredDimension(ww, min((ww * 0.62f).toInt(), context.dp(240))) }
    private fun x(v: Float) = pad + v * (width - 2 * pad)
    private fun y(v: Float) = height - pad - v * (height - 2 * pad)

    override fun onDraw(c: Canvas) {
        p.style = Paint.Style.FILL; p.color = Pal.bgDeep
        c.drawRoundRect(x(0f), y(1f), x(1f), y(0f), context.dpf(6f), context.dpf(6f), p)
        hist?.let { h ->
            val top = h.copyOf().also { it.sort() }[(h.size * 0.985f).toInt()].coerceAtLeast(1).toFloat()
            val path = Path().apply { moveTo(x(0f), y(0f)); for (i in h.indices) lineTo(x(i / (h.size - 1f)), y(min(1f, h[i] / top) * 0.86f)); lineTo(x(1f), y(0f)); close() }
            p.color = 0x26F4EFE4; c.drawPath(path, p)
        }
        p.style = Paint.Style.STROKE; p.strokeWidth = context.dpf(0.7f); p.color = Pal.trackOff
        for (i in 1..3) { c.drawLine(x(i / 4f), y(0f), x(i / 4f), y(1f), p); c.drawLine(x(0f), y(i / 4f), x(1f), y(i / 4f), p) }
        c.drawLine(x(0f), y(0f), x(1f), y(1f), p)
        val t = Grade.curveTable(points, 128)
        val path = Path(); for (i in t.indices) { val px = x(i / 127f); if (i == 0) path.moveTo(px, y(t[i])) else path.lineTo(px, y(t[i])) }
        p.strokeWidth = context.dpf(2f); p.color = ink; c.drawPath(path, p)
        for ((i, q) in points.withIndex()) {
            p.style = Paint.Style.FILL; p.color = if (i == sel) Pal.accentBright else ink; c.drawCircle(x(q.x), y(q.y), context.dpf(if (i == sel) 8f else 6f), p)
            p.color = Pal.bgDeep; c.drawCircle(x(q.x), y(q.y), context.dpf(2.5f), p)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val vx = ((e.x - pad) / (width - 2 * pad)).coerceIn(0f, 1f); val vy = ((height - pad - e.y) / (height - 2 * pad)).coerceIn(0f, 1f)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true); moved = false
                sel = points.indices.minByOrNull { val dx = x(points[it].x) - e.x; val dy = y(points[it].y) - e.y; dx * dx + dy * dy }
                    ?.takeIf { val dx = x(points[it].x) - e.x; val dy = y(points[it].y) - e.y; dx * dx + dy * dy < context.dpf(26f).let { r -> r * r } } ?: -1
                if (sel < 0 && points.size < 10) {
                    onStart(); moved = true
                    val i = points.indexOfFirst { it.x > vx }.let { if (it < 0) points.size else it }
                    points.add(i, Grade.Pt(vx, vy)); sel = i; onLive(points.toList())
                } else if (sel == lastSel && e.eventTime - lastTap < 320 && sel > 0 && sel < points.size - 1) {
                    onStart(); points.removeAt(sel); sel = -1; onLive(points.toList()); onDone()
                }
                lastTap = e.eventTime; lastSel = sel
            }
            MotionEvent.ACTION_MOVE -> if (sel >= 0) {
                if (!moved) { if (abs(x(points[sel].x) - e.x) + abs(y(points[sel].y) - e.y) < context.dpf(4f)) return true; onStart(); moved = true }
                val a = if (sel == 0) 0f else points[sel - 1].x + 0.02f; val b = if (sel == points.size - 1) 1f else points[sel + 1].x - 0.02f
                points[sel] = Grade.Pt(vx.coerceIn(min(a, b), max(a, b)), vy); onLive(points.toList())
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (moved) onDone()
        }
        invalidate(); return true
    }
}

/** A picture tile with its name under it, and a gold edge when chosen. */
class Tile(ctx: Context, val key: String, name: String, private val w: Int, private val h: Int) : View(ctx) {
    var picture: Bitmap? = null; set(v) { field = v; invalidate() }
    var chosen = false; set(v) { field = v; invalidate() }
    /** A dot in the corner: this one is not like the others. */
    var dot = false; set(v) { field = v; invalidate() }
    private val name = name
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clip = Path()

    init { isClickable = true; isFocusable = true; contentDescription = name; foreground = ctx.pressBare(12) }
    override fun onMeasure(a: Int, b: Int) = setMeasuredDimension(w, h + context.dp(22))

    override fun onDraw(c: Canvas) {
        val r = RectF(1f, 1f, w - 1f, h - 1f); val rad = context.dpf(10f)
        clip.rewind(); clip.addRoundRect(r, rad, rad, Path.Direction.CW)
        c.save(); c.clipPath(clip); c.drawColor(Pal.sunken)
        picture?.let { b -> val s = max(w / b.width.toFloat(), h / b.height.toFloat()); val bw = b.width * s; val bh = b.height * s
            c.drawBitmap(b, null, RectF((w - bw) / 2, (h - bh) / 2, (w + bw) / 2, (h + bh) / 2), p) }
        c.restore()
        if (dot) { p.style = Paint.Style.FILL; p.color = Pal.bgDeep; c.drawCircle(w - context.dpf(13f), context.dpf(13f), context.dpf(6.5f), p); p.color = Pal.accentBright; c.drawCircle(w - context.dpf(13f), context.dpf(13f), context.dpf(4f), p) }
        p.style = Paint.Style.STROKE; p.strokeWidth = context.dpf(if (chosen) 2f else 1f); p.color = if (chosen) Pal.accentBright else Pal.borderQuiet
        c.drawRoundRect(r, rad, rad, p); p.style = Paint.Style.FILL
        p.color = if (chosen) Pal.accentBright else Pal.textSecondary; p.textSize = resources.displayMetrics.scaledDensity * 10.5f; p.textAlign = Paint.Align.CENTER
        p.typeface = if (chosen) Type.uiMedium else Type.ui
        c.drawText(android.text.TextUtils.ellipsize(name, android.text.TextPaint(p), w.toFloat(), android.text.TextUtils.TruncateAt.END).toString(), w / 2f, h + context.dpf(15f), p)
    }
}

/** Colours a slider's own track can show. */
object Tracks {
    fun hues(l: Float = 0.72f, c: Float = 0.13f): IntArray = IntArray(13) { lch(l, c, it * 30f) }
    fun lch(l: Float, c: Float, h: Float): Int {
        val r = Math.toRadians(h.toDouble()); val o = FloatArray(3)
        com.oscarvelz.candor.engine.Col.labToLin(l, (c * kotlin.math.cos(r)).toFloat(), (c * kotlin.math.sin(r)).toFloat(), o)
        fun v(i: Int) = (com.oscarvelz.candor.engine.Col.toGam(o[i].coerceIn(0f, 1f)) * 255).toInt()
        return Color.rgb(v(0), v(1), v(2))
    }
}

/** Round colour dot for palettes. */
fun Context.swatch(color: Int, chosen: Boolean, onClick: () -> Unit): View = View(this).apply {
    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color); setStroke(dp(if (chosen) 3 else 1), if (chosen) Pal.accentBright else Pal.border) }
    foreground = pressBare(22)
    layoutParams = android.widget.LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(10) }
    contentDescription = String.format("Color #%06X", color and 0xFFFFFF)
    setOnClickListener { onClick() }
}
