package com.oscarvelz.candor

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * What the editor, the collage and the batch have in common: a card at
 * the top, a canvas, a panel of sections, one worker thread and one way
 * to say that work is running.
 */
abstract class Desk : Activity() {
    protected val executor = Executors.newSingleThreadExecutor()
    protected lateinit var panel: LinearLayout
    protected lateinit var panelScroll: ScrollView
    private lateinit var progressWrap: FrameLayout
    private lateinit var progressLabel: TextView
    private lateinit var progressStop: TextView
    @Volatile protected var stopped = false

    protected val matchW get() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    protected fun full(topDp: Int = 0) = matchW.apply { topMargin = dp(topDp) }
    val wide: Boolean get() = resources.displayMetrics.widthPixels / resources.displayMetrics.density >= 600f

    /** A 48dp icon button. Inside a family card it sits bare; standing alone it carries its own card. */
    protected fun iconBtn(icon: Int, says: String, carded: Boolean = false, onClick: () -> Unit): ImageView = ImageView(this).apply {
        setImageDrawable(resources.getDrawable(icon, theme)); setColorFilter(Pal.text); contentDescription = says
        background = if (carded) pressBg(Pal.sunken, Pal.borderQuiet, 14) else pressBare(12)
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)); padAll(12, 12, 12, 12)
        setOnClickListener { onClick() }
    }

    protected fun topBar(title: String, onBack: () -> Unit): LinearLayout {
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            padAll(6, 6, 6, 6); background = cardBg(Pal.card, Pal.borderQuiet, 18)
            layoutParams = matchW.apply { setMargins(dp(10), dp(10), dp(10), dp(2)) }
        }
        top.addView(iconBtn(R.drawable.ic_back, "Back") { onBack() })
        top.addView(TextView(this).apply { text = title; tPanelTitle(); textSize = 19f; maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4) } })
        return top
    }

    protected fun saveBtn(label: String = "Save", onClick: () -> Unit) = TextView(this).apply {
        text = label; styleGoldButton(); padAll(20, 12, 20, 12)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        setOnClickListener { onClick() }
    }

    /** Canvas above and panel below on a phone; side by side on a wide screen. */
    protected fun layOut(top: View, canvas: View, under: View?, canvasWeight: Float = 1.45f, panelWeight: Float = 1f) {
        val w = wide
        val root = LinearLayout(this).apply { orientation = if (w) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL; setBackgroundColor(Pal.bg) }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(left, if (w) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f) else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        left.addView(top)
        left.addView(canvas, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, if (w) 1f else canvasWeight).apply { setMargins(dp(10), dp(6), dp(10), dp(2)) })
        under?.let { left.addView(it) }
        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(14, 10, 14, 14) }
        panelScroll = ScrollView(this).apply { addView(panel); isVerticalScrollBarEnabled = false; background = cardBg(Pal.card, Pal.border, 20); clipToOutline = true }
        if (w) root.addView(panelScroll, LinearLayout.LayoutParams(dp(400), ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(0, dp(10), dp(10), dp(10)) })
        else left.addView(panelScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, panelWeight).apply { setMargins(dp(10), dp(6), dp(10), dp(10)) })
        val frame = FrameLayout(this)
        frame.addView(root)
        frame.addView(progress(), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(frame)
    }

    /** Some panels need more room than others: the curve is drawn by hand. */
    protected fun panelRoom(weight: Float = 1f) {
        val lp = panelScroll.layoutParams as? LinearLayout.LayoutParams ?: return
        if (wide || lp.weight == weight) return
        lp.weight = weight; panelScroll.layoutParams = lp
    }

    private fun progress(): View {
        progressWrap = FrameLayout(this).apply { setBackgroundColor(Pal.scrim); visibility = View.GONE; isClickable = true }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = cardBg(Pal.card, Pal.border, 20); padAll(28, 22, 28, 18); minimumWidth = dp(200) }
        inner.addView(ProgressBar(this).apply { indeterminateTintList = android.content.res.ColorStateList.valueOf(Pal.accent) })
        progressLabel = TextView(this).apply { tBody(); gravity = Gravity.CENTER; setTextColor(Pal.accentBright); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) } }
        inner.addView(progressLabel)
        progressStop = TextView(this).apply { text = "Stop"; styleGhostButton(); visibility = View.GONE; setOnClickListener { stopped = true; isEnabled = false; progressLabel.text = "Stopping" }
            layoutParams = LinearLayout.LayoutParams(dp(140), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) } }
        inner.addView(progressStop)
        progressWrap.addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        return progressWrap
    }

    protected val working: Boolean get() = progressWrap.visibility == View.VISIBLE

    protected fun showProgress(label: String, canStop: Boolean = false) {
        progressLabel.text = label; stopped = false
        progressStop.visibility = if (canStop) View.VISIBLE else View.GONE; progressStop.isEnabled = true
        progressWrap.visibility = View.VISIBLE
    }
    protected fun sayProgress(s: String) = runOnUiThread { if (!stopped) progressLabel.text = s }
    protected fun hideProgress() { progressWrap.visibility = View.GONE }

    private var jobs = 0

    /** Run off the UI thread under the scrim. A failure is told in full, with [onFail] to put things back. */
    protected fun runWork(label: String, canStop: Boolean = false, onFail: () -> Unit = {}, block: () -> Unit) {
        showProgress(label, canStop); jobs++
        quietly {
            var bad: Throwable? = null
            try { block() } catch (e: Throwable) { bad = e }
            runOnUiThread {
                // One piece of work may have started the next: the scrim stays until the last is done.
                if (--jobs == 0) hideProgress()
                bad?.let { e ->
                    onFail()
                    if (!isFinishing) AlertDialog.Builder(this).setTitle("$label failed")
                        .setMessage(if (e is OutOfMemoryError) "The phone ran out of memory for this photo. Try a smaller crop, or close other apps." else "Nothing was changed: your photo is as it was.\n\nWhat the phone answered: ${e.message ?: e.toString()}")
                        .setPositiveButton("OK", null).show()
                }
            }
        }
    }

    /** On the same worker, with nothing on screen. */
    protected fun quietly(block: () -> Unit) { try { executor.execute(block) } catch (e: RejectedExecutionException) { } }

    protected fun toast(s: String) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    override fun onDestroy() { super.onDestroy(); executor.shutdown() }

    // ---------- panel pieces ----------

    private var target: LinearLayout? = null

    protected fun panelStart(title: String, sub: String? = null, vararg actions: View) {
        panel.removeAllViews(); target = null
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; layoutParams = matchW; minimumHeight = dp(40) }
        head.addView(TextView(this).apply { text = title; tPanelTitle(); layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        actions.forEach { head.addView(it) }
        panel.addView(head)
        if (sub != null) panel.addView(TextView(this).apply { text = sub; tSecondary(); layoutParams = full(2) })
    }

    /** A small text action for the panel's head. */
    protected fun headBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; setTextColor(Pal.accentBright); textSize = 13f; typeface = Type.uiMedium; gravity = Gravity.CENTER
        background = pressBare(10); padAll(10, 0, 10, 0); minHeight = dp(40)
        setOnClickListener { onClick() }
    }

    /** A territory card; whatever is added next lands inside it until the next one. */
    protected fun section(title: String): LinearLayout {
        val s = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = cardBg(Pal.sunken, Pal.borderQuiet, 16); padAll(12, 10, 12, 10); layoutParams = full(10) }
        s.addView(TextView(this).apply { text = title.uppercase(); tSection() })
        panel.addView(s); target = s
        return s
    }

    protected fun put(v: View, topDp: Int = 0) { (v.layoutParams as? LinearLayout.LayoutParams ?: matchW).let { it.topMargin = dp(topDp); v.layoutParams = it }; (target ?: panel).addView(v) }

    protected fun note(s: String) = put(TextView(this).apply { text = s; tSecondary(); textSize = 12.5f }, 6)

    protected fun row(vararg views: View) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        views.forEach { r.addView(it) }; flushRow(r); put(r, 8)
    }

    protected fun btn(label: String, gold: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label; if (gold) styleGoldButton() else styleGhostButton(); textSize = 13.5f; maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END; padAll(8, 11, 8, 11)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener { onClick() }
    }

    /** One choice out of a few, sharing the width. */
    protected fun <T> pickRow(options: List<Pair<T, String>>, now: T, onPick: (T) -> Unit) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((v, label) in options) r.addView(TextView(this).apply {
            text = label; styleChip(v == now); maxLines = 1; padAll(4, 10, 4, 10); isSelected = v == now
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onPick(v) }
        })
        flushRow(r, 6); put(r, 8)
    }

    /** One choice out of many, in a row that scrolls to the chosen one. */
    protected fun <T> pickStrip(options: List<Pair<T, String>>, now: T, onPick: (T) -> Unit) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var chosen: View? = null
        for ((v, label) in options) r.addView(TextView(this).apply {
            text = label; styleChip(v == now); maxLines = 1; isSelected = v == now; if (v == now) chosen = this
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) }
            setOnClickListener { onPick(v) }
        })
        put(strip(r).also { s -> chosen?.let { c -> s.post { s.scrollTo((c.left - s.width / 2 + c.width / 2).coerceAtLeast(0), 0) } } }, 8)
    }

    protected fun strip(r: View): HorizontalScrollView = HorizontalScrollView(this).apply { addView(r); isHorizontalScrollBarEnabled = false; layoutParams = matchW }

    protected fun slide(label: String, lo: Int, hi: Int, value: Int, rest: Int = 0, colors: IntArray? = null, fmt: ((Int) -> String)? = null,
                        onStart: () -> Unit = {}, onDone: (Int) -> Unit = {}, onLive: (Int) -> Unit = {}): Slide {
        val s = if (fmt != null) Slide(this, label, lo, hi, value, rest, colors, fmt) else Slide(this, label, lo, hi, value, rest, colors)
        s.onStart = onStart; s.onLive = onLive; s.onDone = onDone
        put(s); return s
    }

    protected fun swatches(colors: List<Int>, now: Int?, onPick: (Int) -> Unit) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in colors) r.addView(swatch(c, c == now) { onPick(c) })
        r.addView(TextView(this).apply {
            text = "+"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(Pal.accentBright); background = pressBg(Pal.card, Pal.border, 20); contentDescription = "Another color"
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)); setOnClickListener { askColor(now ?: Color.WHITE, onPick) } })
        put(strip(r), 8)
    }

    /** Any colour: hue, strength and light, with its hex to type or read. */
    protected fun askColor(start: Int, onPick: (Int) -> Unit) {
        val hsv = FloatArray(3); Color.colorToHSV(start, hsv)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(22, 14, 22, 0) }
        val show = View(this).apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)) }
        val hex = EditText(this).apply { setTextColor(Pal.text); textSize = 15f; typeface = Typeface.MONOSPACE; isSingleLine = true; contentDescription = "Color code" }
        fun paint() { val c = Color.HSVToColor(hsv); show.background = cardBg(c, Pal.border, 14); val t = String.format("#%06X", c and 0xFFFFFF); if (!hex.hasFocus() && hex.text.toString() != t) hex.setText(t) }
        box.addView(show)
        val hues = IntArray(13) { Color.HSVToColor(floatArrayOf(it * 30f, 1f, 1f)) }
        val h = Slide(this, "Hue", 0, 360, hsv[0].toInt(), 0, hues); h.onLive = { hex.clearFocus(); hsv[0] = it % 360f; paint() }
        val s = Slide(this, "Strength", 0, 100, (hsv[1] * 100).toInt(), 0); s.onLive = { hex.clearFocus(); hsv[1] = it / 100f; paint() }
        val v = Slide(this, "Light", 0, 100, (hsv[2] * 100).toInt(), 0); v.onLive = { hex.clearFocus(); hsv[2] = it / 100f; paint() }
        for (x in listOf(h, s, v)) box.addView(x, matchW)
        box.addView(hex, matchW); paint()
        AlertDialog.Builder(this).setTitle("Color").setView(box)
            .setPositiveButton("Use it") { _, _ ->
                val typed = if (hex.hasFocus()) try { Color.parseColor(hex.text.toString().trim().let { if (it.startsWith("#")) it else "#$it" }) or 0xFF000000.toInt() } catch (e: Exception) { null } else null
                onPick(typed ?: Color.HSVToColor(hsv))
            }.setNegativeButton("Cancel", null).show()
    }

    protected fun ask(title: String, start: String, lines: Boolean = false, onText: (String) -> Unit) {
        val input = EditText(this).apply { setText(start); setTextColor(Pal.text); setSelection(text.length); isSingleLine = !lines; if (lines) { minLines = 2; maxLines = 5 } }
        val wrap = FrameLayout(this).apply { padAll(22, 8, 22, 0); addView(input) }
        AlertDialog.Builder(this).setTitle(title).setView(wrap)
            .setPositiveButton("OK") { _, _ -> val t = input.text.toString().trim(); if (t.isNotEmpty()) onText(t) }
            .setNegativeButton("Cancel", null).show()
    }

    protected fun choose(title: String, items: List<String>, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(items.toTypedArray()) { _, i -> onPick(i) }.setNegativeButton("Cancel", null).show()
    }
}
