package com.oscarvelz.candor

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import com.oscarvelz.candor.engine.Cut
import com.oscarvelz.candor.engine.Mosaic
import com.oscarvelz.candor.engine.Seam
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Collage: 2 to 12 photos on a page of any shape. Everything is moved on
 * the page itself: drag a photo inside its box, pinch it, drag a divider,
 * hold a photo and drop it on another to swap them.
 */
class CollageActivity : Desk() {

    companion object {
        const val EXTRA_URIS = "uris"; const val EXTRA_DRAFT = "draft"
        const val MAX = 12
        private const val ADD = 81; private const val REPLACE = 82
    }

    /** Photos as decoded, and as shown (with their look). An index never changes meaning: undo relies on it. */
    val photos = ArrayList<Bitmap>()
    private val shown = ArrayList<Bitmap>()
    private val shownLook = ArrayList<String?>()
    private val focus = ArrayList<PointF>()
    private var blurred: Bitmap? = null; private var blurredOf = -1
    var state: CollageState? = null; private set
    private val undo = ArrayList<CollageState>(); private val redo = ArrayList<CollageState>()
    private var selected = -1
    private var tab = "layout"
    private var draftId: String? = null; private var dirty = false; private var savedPhotos = 0
    lateinit var page: PageView; private set
    private lateinit var undoBtn: ImageView; private lateinit var redoBtn: ImageView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); dressWindow()
        val top = topBar("Collage") { leave() }
        val hist = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = cardBg(Pal.sunken, Pal.borderQuiet, 14); padAll(3, 3, 3, 3)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) } }
        undoBtn = iconBtn(R.drawable.ic_undo, "Undo") { step(undo, redo) }; redoBtn = iconBtn(R.drawable.ic_redo, "Redo") { step(redo, undo) }
        hist.addView(undoBtn); hist.addView(redoBtn); top.addView(hist)
        top.addView(saveBtn { if (state != null) { tab = "save"; showPanel() } })
        page = PageView(this)
        val canvas = FrameLayout(this).apply { background = cardBg(Pal.bgDeep, Pal.borderQuiet, 20); addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(dp(10), dp(10), dp(10), dp(10)) }) }
        layOut(top, canvas, null, 1.5f, 1f)
        refreshButtons()
        val did = savedInstanceState?.getString("draft") ?: intent.getStringExtra(EXTRA_DRAFT)
        val uris = intent.getStringArrayExtra(EXTRA_URIS)?.map { Uri.parse(it) } ?: emptyList()
        runWork("Loading photos", onFail = { finish() }) {
            val d = did?.let { x -> Drafts.list(this).firstOrNull { it.id == x && it.isCollage } }
            if (d != null) {
                val s = CollageState.fromJson(JSONObject(File(d.dir, "collage.json").readText()))
                val bs = generateSequence(0) { it + 1 }.map { File(d.dir, "photo-$it.jpg") }.takeWhile { it.exists() }.map { BitmapFactory.decodeFile(it.absolutePath) }.toList()
                check(bs.isNotEmpty() && bs.none { it == null }) { "This collage's photos could not be read" }
                val fs = bs.map { spotOf(it!!) }
                runOnUiThread { draftId = d.id; bs.forEachIndexed { i, b -> take(b!!, fs[i]) }; savedPhotos = photos.size; state = s; applyLooks(); showPanel() }
            } else {
                val side = sideFor(uris.size)
                val bs = uris.take(MAX).mapNotNull { Photos.decode(this, it, side) }
                val fs = bs.map { spotOf(it) }
                runOnUiThread { if (bs.size < 2) { toast("Pick at least two photos"); finish() } else start(bs, fs) }
            }
        }
    }

    private fun sideFor(n: Int) = if (n <= 3) 3000 else if (n <= 6) 2400 else 1800

    private fun spotOf(b: Bitmap): PointF {
        if (Pack.has(this, Pack.YUNET)) try {
            val f = Ai.detectFaces(this, b)
            if (f.isNotEmpty()) { val r = RectF(f[0]); f.forEach { r.union(it) }; return PointF(r.centerX() / b.width, r.centerY() / b.height) }
        } catch (e: Exception) { }
        return CollageArt.interest(b)
    }

    private fun take(b: Bitmap, f: PointF) { photos.add(b); shown.add(b); shownLook.add(null); focus.add(f) }

    /** For the first show and the tests: photos in, the best-fitting layout out. */
    fun start(bs: List<Bitmap>, fs: List<PointF> = bs.map { CollageArt.interest(it) }) {
        bs.forEachIndexed { i, b -> take(b, fs[i]) }
        val (l, o) = Mosaic.best(bs.map { it.width / it.height.toFloat() }, 1f)
        state = CollageState(l, o.map { fresh(it) }); dirty = true; page.invalidate(); showPanel()
    }

    private fun fresh(i: Int) = Spot(i, 1f, focus[i].x, focus[i].y)

    fun change(live: Boolean = false, f: (CollageState) -> CollageState) {
        val s = state ?: return; val n = f(s); if (n == s) return
        if (!live) { undo.add(s); if (undo.size > 80) undo.removeAt(0); redo.clear() }
        state = n; dirty = true; refreshButtons(); applyLooks(); page.invalidate()
    }
    /** Remember the page before a drag that will send many live changes. */
    private var held: CollageState? = null
    private fun hold() { held = state }
    private fun release() { val h = held; held = null; if (h != null && h != state) { undo.add(h); redo.clear(); dirty = true; refreshButtons() } }

    private fun step(from: ArrayList<CollageState>, to: ArrayList<CollageState>) {
        if (from.isEmpty()) return
        to.add(state!!); state = from.removeAt(from.lastIndex); selected = -1; dirty = true
        refreshButtons(); applyLooks(); page.invalidate(); showPanel()
    }
    private fun refreshButtons() { undoBtn.alpha = if (undo.isEmpty()) 0.35f else 1f; redoBtn.alpha = if (redo.isEmpty()) 0.35f else 1f }

    /** Bring each photo to the look its spot asks for, on the worker. */
    private fun applyLooks() {
        val s = state ?: return
        for (sp in s.spots) if (shownLook[sp.photo] != sp.look) {
            shownLook[sp.photo] = sp.look; val i = sp.photo; val id = sp.look
            quietly { val g = Recipes.byId(this, id)?.grade; val b = if (g == null) photos[i] else Develops.whole(photos[i], g)
                runOnUiThread { if (shownLook[i] == id) { shown[i] = b; blurredOf = -1; page.invalidate() } } }
        }
    }

    private fun groundPhoto(): Bitmap? {
        val s = state ?: return null
        if (!s.blurGround) return null
        val i = s.spots[0].photo
        if (blurredOf != i) { blurred = CollageArt.backdrop(shown[i]); blurredOf = i }
        return blurred
    }

    // ---------- panel ----------

    private fun showPanel() {
        val s = state ?: return
        val n = s.spots.size
        panelStart(if (tab == "save") "Save" else if (tab == "photo" && selected >= 0) "Photo ${selected + 1}" else "Collage", null,
            headBtn("Auto") { change { auto(it) }; toast("Arranged to cut away the least") }, headBtn("Add photos") { if (n >= MAX) toast("$MAX photos is the limit") else pick(ADD, true) })
        pickRow(listOf("layout" to "Layout", "photo" to "Photo", "style" to "Style", "ground" to "Ground"), tab) { tab = it; if (it == "photo" && selected < 0) selected = 0; page.invalidate(); showPanel() }
        when (tab) {
            "layout" -> {
                section("Layout")
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val shapeNow = plain(s.layout)
                for (l in Mosaic.layouts(n)) r.addView(LayoutIcon(this, l, s.shape, plain(l) == shapeNow).apply { setOnClickListener { change { x -> x.copy(layout = l, slant = if (CollageArt.leans(l)) x.slant else 0) }; showPanel() } })
                val st = strip(r); st.setOnScrollChangeListener { _, x, _, _, _ -> layoutScroll = x }; put(st, 8); st.post { st.scrollTo(layoutScroll, 0) }
                section("Page")
                pickStrip(listOf(1f to "1:1", 0.8f to "4:5", 0.75f to "3:4", 9 / 16f to "9:16", 2 / 3f to "2:3", 1.25f to "5:4", 1.5f to "3:2", 16 / 9f to "16:9", 210 / 297f to "A4"), s.shape) { q -> change { it.copy(shape = q) }; showPanel() }
                note("Drag a divider to size the boxes. Hold a photo and drop it on another to swap them.")
            }
            "photo" -> photoTab(s)
            "style" -> {
                section("Style")
                live("Gaps", 0, 60, s.gap, 14) { x, v -> x.copy(gap = v) }
                live("Border", 0, 100, s.margin, 14) { x, v -> x.copy(margin = v) }
                live("Round corners", 0, 100, s.round, 0) { x, v -> x.copy(round = v) }
                live("Shadow", 0, 100, s.shadow, 0) { x, v -> x.copy(shadow = v) }
                if (CollageArt.leans(s.layout)) live("Lean", -100, 100, s.slant, 0) { x, v -> x.copy(slant = v) } else note("Rows and columns can also lean; pick one in Layout.")
            }
            "ground" -> {
                section("Color")
                swatches(listOf(Color.parseColor("#100F13"), Color.WHITE, Color.parseColor("#F3E3C3"), Color.parseColor("#D6B25E"), Color.parseColor("#C96A5E"), Color.parseColor("#E5A0B4"), Color.parseColor("#6E8F7A"), Color.parseColor("#4B7A8C"), Color.parseColor("#27364F")),
                    if (s.blurGround || s.ground2 != 0) null else s.ground) { c -> change { it.copy(ground = c, ground2 = 0, blurGround = false) }; showPanel() }
                section("Gradient")
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for ((a, b) in gradients) r.addView(View(this).apply {
                    val on = !s.blurGround && s.ground == a && s.ground2 == b
                    background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(a, b)).apply { cornerRadius = dpf(12f); setStroke(dp(if (on) 3 else 1), if (on) Pal.accentBright else Pal.border) }
                    layoutParams = LinearLayout.LayoutParams(dp(56), dp(44)).apply { rightMargin = dp(8) }; contentDescription = "Gradient"
                    setOnClickListener { change { it.copy(ground = a, ground2 = b, blurGround = false) }; showPanel() } })
                put(strip(r), 8)
                section("Photo")
                row(btn(if (s.blurGround) "Soft photo: on" else "Use a soft photo", s.blurGround) { change { it.copy(blurGround = !it.blurGround) }; showPanel() })
            }
            "save" -> {
                section("Size")
                pickRow(listOf(2048 to "2048", 3000 to "3000", 4096 to "4096"), outSide) { outSide = it; showPanel() }
                val w = if (s.shape >= 1) outSide else Math.round(outSide * s.shape); val h = if (s.shape >= 1) Math.round(outSide / s.shape) else outSide
                row(btn("Open in the editor") { toEditor() }, btn("Save $w x $h", true) { export() })
                note("In the editor the page becomes one photo you can write on, develop and add layers to. This collage stays in your drafts.")
            }
        }
    }
    private var layoutScroll = 0; private var outSide = 3000

    /** The layout's shape without its exact weights, to know which icon is the current one. */
    private fun plain(l: String): String {
        fun f(c: Cut): String {
            if (c !is Cut.Split) return "."
            val least = c.parts.minOf { it.weight }
            return (if (c.row) "r(" else "c(") + c.parts.joinToString("") { p -> f(p) + (if (p.weight > least * 1.3f) "+" else "") } + ")"
        }
        return f(Mosaic.parse(l))
    }

    private val gradients = listOf("#2A2140" to "#C96A5E", "#0F2A33" to "#4B7A8C", "#F6D9A8" to "#C9756B", "#F4EFE4" to "#CBB88F", "#1B1A1F" to "#4A4650", "#9CC3E5" to "#E5A0B4", "#23402F" to "#B9B173").map { Color.parseColor(it.first) to Color.parseColor(it.second) }

    private fun live(n: String, lo: Int, hi: Int, v: Int, rest: Int, f: (CollageState, Int) -> CollageState) =
        slide(n, lo, hi, v, rest, onStart = { hold() }, onDone = { release() }) { x -> change(live = true) { f(it, x) } }

    private fun auto(s: CollageState): CollageState {
        val (l, o) = Mosaic.best(s.spots.map { p -> photos[p.photo].let { val a = it.width / it.height.toFloat(); if (p.turn % 2 != 0) 1 / a else a } }, s.shape)
        return s.copy(layout = l, slant = 0, spots = o.map { s.spots[it].copy(zoom = 1f, px = if (s.spots[it].turn == 0) focus[s.spots[it].photo].x else 0.5f, py = if (s.spots[it].turn == 0) focus[s.spots[it].photo].y else 0.5f) })
    }

    private fun photoTab(s: CollageState) {
        if (selected !in s.spots.indices) { note("Tap a photo on the page."); return }
        val i = selected; val sp = s.spots[i]
        fun edit(live: Boolean = false, f: (Spot) -> Spot) = change(live) { x -> x.copy(spots = x.spots.mapIndexed { k, q -> if (k == i) f(q) else q }) }
        section("Place")
        slide("Zoom", 100, 400, (sp.zoom * 100).toInt(), 100, fmt = { "$it%" }, onStart = { hold() }, onDone = { release() }) { v -> edit(true) { it.copy(zoom = v / 100f) } }
        row(btn("Turn") { edit { it.copy(turn = (it.turn + 1) % 4, px = 0.5f, py = 0.5f) } }, btn("Flip") { edit { it.copy(flip = !it.flip, px = 1 - it.px) } },
            btn("Replace") { pick(REPLACE, false) }, btn("Remove") { remove(i) })
        section("Look")
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tiles = ArrayList<Pair<Tile, String?>>()
        for (l in listOf(null) + Recipes.all(this).filter { it.kit == null }) { val t = Tile(this, l?.id ?: "none", l?.name ?: "Original", dp(70), dp(70)).apply { chosen = sp.look == l?.id
            layoutParams = LinearLayout.LayoutParams(dp(70), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }; setOnClickListener { edit { it.copy(look = l?.id) }; showPanel() } }; r.addView(t); tiles.add(t to l?.id) }
        val st = strip(r); st.setOnScrollChangeListener { _, x, _, _, _ -> lookScroll = x }; put(st, 8); st.post { st.scrollTo(lookScroll, 0) }
        row(btn("This look on every photo") { change { x -> x.copy(spots = x.spots.map { it.copy(look = sp.look) }) } })
        val src = photos[sp.photo]; val run = ++tileRun
        quietly { val b = Mips.fit(src, 150)
            for ((t, id) in tiles) { if (run != tileRun) return@quietly; val p = Recipes.byId(this, id)?.let { Develops.whole(b, it.grade) } ?: b; runOnUiThread { t.picture = p } } }
    }
    private var lookScroll = 0; private var tileRun = 0

    private fun remove(i: Int) {
        if (state!!.spots.size <= 2) { toast("A collage needs at least two photos"); return }
        selected = -1; tab = "layout"
        change { x ->
            val left = x.spots.filterIndexed { k, _ -> k != i }
            val shapes = left.map { val b = photos[it.photo]; b.width / b.height.toFloat() }
            val (l, o) = Mosaic.best(shapes, x.shape)
            x.copy(layout = l, spots = o.map { left[it] }, slant = 0)
        }
        showPanel()
    }

    // ---------- photos in ----------

    private fun pick(req: Int, many: Boolean) = startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*"; addCategory(Intent.CATEGORY_OPENABLE); putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many) }, req)

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val s = state ?: return
        if (resultCode != RESULT_OK || data == null) return
        val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
        val room = if (requestCode == REPLACE) 1 else MAX - s.spots.size; val at = selected
        runWork("Loading photos") {
            val bs = uris.take(room).mapNotNull { Photos.decode(this, it, sideFor(photos.size + 1)) }; val fs = bs.map { spotOf(it) }
            runOnUiThread {
                if (bs.isEmpty()) { toast("Could not open that photo"); return@runOnUiThread }
                val first = photos.size; bs.forEachIndexed { i, b -> take(b, fs[i]) }
                if (requestCode == REPLACE && at in s.spots.indices) change { x -> x.copy(spots = x.spots.mapIndexed { k, q -> if (k == at) fresh(first).copy(look = q.look) else q }) }
                else change { x -> auto(x.copy(spots = x.spots + bs.indices.map { fresh(first + it) })) }
                if (uris.size > room) toast("$MAX photos is the limit; the rest were left out")
                showPanel()
            }
        }
    }

    // ---------- out ----------

    private fun export() {
        if (Photos.needsGrant(this)) { requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 42); toast("Allow storage once, then press Save again"); return }
        val s = state!!; val side = outSide
        runWork("Saving collage") {
            val out = CollageArt.render(s, shown.toList(), side, groundPhoto())
            val uri = Photos.save(this, out, "Candor_collage_${System.currentTimeMillis()}", Photos.Format.JPEG)?.uri
            runOnUiThread { if (uri != null) Photos.savedDialog(this, "Collage saved", "In your gallery, in the Candor folder, at ${out.width} x ${out.height}.", listOf(uri), "image/jpeg") else toast("Save failed") }
        }
    }

    private fun toEditor() {
        val s = state!!; saveDraft()
        runWork("Opening the editor") {
            val out = CollageArt.render(s, shown.toList(), 4096, groundPhoto())
            val id = Drafts.save(this, null, out, out, emptyList())
            runOnUiThread { startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_DRAFT, id).putExtra(EditorActivity.EXTRA_TOOL, "looks")) }
        }
    }

    private fun saveDraft() {
        val s = state ?: return
        dirty = false
        val id = draftId ?: "c${System.currentTimeMillis()}".also { draftId = it }
        val from = savedPhotos; val ps = photos.toList(); savedPhotos = ps.size; val sh = shown.toList()
        val app = applicationContext
        quietly {
            try {
                val dir = File(Drafts.root(app), id).apply { mkdirs() }
                for (i in from until ps.size) FileOutputStream(File(dir, "photo-$i.jpg")).use { ps[i].compress(Bitmap.CompressFormat.JPEG, 95, it) }
                val t = CollageArt.render(s, sh, 400, if (s.blurGround) CollageArt.backdrop(sh[s.spots[0].photo]) else null)
                FileOutputStream(File(dir, "thumb.jpg")).use { t.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                File(dir, "collage.json").writeText(s.toJson().toString())
                File(dir, "ts.txt").writeText(System.currentTimeMillis().toString())
            } catch (e: Exception) { /* the last good draft stays */ }
        }
    }

    private fun leave() { if (dirty) { saveDraft(); toast("Draft saved") }; finish() }
    @Deprecated("Deprecated in Java") override fun onBackPressed() { if (tab == "save") { tab = "layout"; showPanel() } else leave() }
    override fun onPause() { super.onPause(); if (dirty) saveDraft() }
    override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); draftId?.let { b.putString("draft", it) } }

    // ---------- the page ----------

    inner class PageView(ctx: Context) : View(ctx) {
        private val r = RectF()
        private var seam: Seam? = null; private var tree: Cut? = null
        private var cell = -1; private var lastX = 0f; private var lastY = 0f; private var downX = 0f; private var downY = 0f; private var moved = false
        private var pinchD = 0f; private var pinchZ = 1f; private var pinching = false
        private var carrying = -1; private var over = -1; private var fx = 0f; private var fy = 0f
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dpf(2.5f); color = Pal.accentBright }
        private val longPress = Runnable { if (cell >= 0 && !moved && !pinching) { carrying = cell; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); invalidate() } }

        private fun fit(): RectF {
            val q = state?.shape ?: 1f
            var w = width.toFloat(); var h = w / q; if (h > height) { h = height.toFloat(); w = h * q }
            r.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2); return r
        }

        override fun onDraw(c: Canvas) {
            val s = state ?: return; val f = fit()
            c.save(); c.translate(f.left, f.top); c.clipRect(0f, 0f, f.width(), f.height())
            CollageArt.draw(c, s, shown, f.width(), f.height(), groundPhoto())
            val bs = CollageArt.boxes(s, f.width(), f.height())
            val mark = if (carrying >= 0) over else if (tab == "photo") selected else -1
            if (mark in bs.indices) c.drawPath(CollageArt.outline(s, mark, bs, f.width(), f.height()), edge)
            if (carrying in bs.indices) {
                val b = Mips.fit(shown[s.spots[carrying].photo], 300); val k = dpf(110f) / max(b.width, b.height)
                c.drawBitmap(b, null, RectF(fx - b.width * k / 2, fy - b.height * k / 2, fx + b.width * k / 2, fy + b.height * k / 2), Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 225 })
            }
            c.restore()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val s = state ?: return false
            val f = fit(); val x = e.x - f.left; val y = e.y - f.top; val w = f.width(); val h = f.height(); val u = min(w, h) / 1000f
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    downX = x; downY = y; lastX = x; lastY = y; moved = false; pinching = false; hold()
                    tree = Mosaic.parse(s.layout)
                    seam = Mosaic.seams(tree!!, w, h, s.gap * u, s.margin * u).filter { q -> val along = if (q.split.row) y in q.area.t..q.area.b else x in q.area.l..q.area.r
                        along && abs((if (q.split.row) x else y) - q.at) < max(dpf(14f), s.gap * u / 2 + dpf(6f)) }.minByOrNull { q -> abs((if (q.split.row) x else y) - q.at) }
                    cell = CollageArt.boxes(s, w, h).indexOfFirst { it.has(x, y) }
                    if (seam == null) postDelayed(longPress, 380)
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2 && carrying < 0) {
                    removeCallbacks(longPress); seam = null; pinching = true
                    if (cell < 0) cell = CollageArt.boxes(s, w, h).indexOfFirst { it.has(e.getX(1) - f.left, e.getY(1) - f.top) }
                    pinchD = max(1f, hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))); pinchZ = s.spots.getOrNull(cell)?.zoom ?: 1f
                    lastX = (e.getX(0) + e.getX(1)) / 2 - f.left; lastY = (e.getY(0) + e.getY(1)) / 2 - f.top
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && hypot(x - downX, y - downY) > dpf(6f)) { moved = true; removeCallbacks(longPress) }
                    if (carrying >= 0) { fx = x; fy = y; over = CollageArt.boxes(s, w, h).indexOfFirst { it.has(x, y) }.let { if (it == carrying) -1 else it }; invalidate(); return true }
                    if (pinching && e.pointerCount >= 2) {
                        val d = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0)); val mx = (e.getX(0) + e.getX(1)) / 2 - f.left; val my = (e.getY(0) + e.getY(1)) / 2 - f.top
                        slideCell(mx - lastX, my - lastY, (pinchZ * d / pinchD).coerceIn(1f, 6f)); lastX = mx; lastY = my; return true
                    }
                    if (!moved || pinching) return true
                    val q = seam
                    if (q != null) { Mosaic.drag(q, (if (q.split.row) x - lastX else y - lastY), s.gap * u, 60 * u)
                        // The seam's own position follows its new weights.
                        val t = tree!!; change(true) { it.copy(layout = t.toString()) }
                        val k = Mosaic.seams(t, w, h, s.gap * u, s.margin * u).firstOrNull { it.split === q.split && it.index == q.index }; if (k != null) seam = k
                    } else slideCell(x - lastX, y - lastY, null)
                    lastX = x; lastY = y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(longPress)
                    if (carrying >= 0 && over >= 0 && e.actionMasked == MotionEvent.ACTION_UP) { val a = carrying; val b = over
                        change(true) { q -> val l = q.spots.toMutableList(); val t = l[a]; l[a] = l[b].copy(zoom = 1f); l[b] = t.copy(zoom = 1f); q.copy(spots = l) }; selected = b }
                    else if (!moved && carrying < 0 && !pinching && cell >= 0) { selected = cell; tab = "photo" }
                    val tapped = !moved || carrying >= 0
                    carrying = -1; over = -1; seam = null; pinching = false; cell = -1; release(); invalidate()
                    if (tapped || tab == "photo") showPanel()
                }
            }
            return true
        }

        /** Drag the photo with the finger; the box stays covered, so the drag simply stops at its edge. */
        private fun slideCell(dx: Float, dy: Float, zoom: Float?) {
            val s = state ?: return; val sp = s.spots.getOrNull(cell) ?: return
            val f = fit(); val bs = CollageArt.boxes(s, f.width(), f.height()); val o = RectF(); CollageArt.outline(s, cell, bs, f.width(), f.height()).computeBounds(o, true)
            val b = photos[sp.photo]; val side = sp.turn % 2 != 0
            val pw = if (side) b.height else b.width; val ph = if (side) b.width else b.height
            val z = zoom ?: sp.zoom
            val k = max(o.width() / pw, o.height() / ph) * z
            val hx = o.width() / (pw * k) / 2; val hy = o.height() / (ph * k) / 2
            val nx = (sp.px.coerceIn(min(hx, .5f), max(1 - hx, .5f)) - dx / (pw * k)).coerceIn(min(hx, .5f), max(1 - hx, .5f))
            val ny = (sp.py.coerceIn(min(hy, .5f), max(1 - hy, .5f)) - dy / (ph * k)).coerceIn(min(hy, .5f), max(1 - hy, .5f))
            val c = cell
            change(true) { q -> q.copy(spots = q.spots.mapIndexed { i, w -> if (i == c) w.copy(zoom = z, px = nx, py = ny) else w }) }
        }
    }
}

/** A layout drawn as itself, in the page's own shape. */
class LayoutIcon(ctx: Context, layout: String, shape: Float, private val on: Boolean) : View(ctx) {
    private val cut = Mosaic.parse(layout); private val w: Int; private val h: Int
    init {
        val side = ctx.dp(58); w = if (shape >= 1) side else max(ctx.dp(36), (side * shape).toInt()); h = if (shape >= 1) max(ctx.dp(36), (side / shape).toInt()) else side
        layoutParams = LinearLayout.LayoutParams(w + ctx.dp(12), ctx.dp(70)).apply { rightMargin = ctx.dp(6) }
        background = ctx.pressBg(if (on) Pal.accentSoft else Pal.card, if (on) Pal.accent else Pal.borderQuiet, 10); contentDescription = "Layout of ${cut.count} photos"; isSelected = on
    }
    override fun onDraw(c: Canvas) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = if (on) Pal.accentBright else Pal.textSecondary }
        c.translate((width - w) / 2f, (height - h) / 2f)
        for (b in Mosaic.boxes(cut, w.toFloat(), h.toFloat(), context.dpf(2.5f), 0f)) c.drawRoundRect(b.l, b.t, b.r, b.b, context.dpf(2f), context.dpf(2f), p)
    }
}
