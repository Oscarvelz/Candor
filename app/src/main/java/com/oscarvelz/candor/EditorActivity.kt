package com.oscarvelz.candor

import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.oscarvelz.candor.engine.Auto
import com.oscarvelz.candor.engine.Band
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.Look
import com.oscarvelz.candor.engine.Looks
import com.oscarvelz.candor.engine.Mode
import com.oscarvelz.candor.engine.P
import com.oscarvelz.candor.engine.Planes
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * The editor. Edits to light and colour are layers with a recipe, never
 * pixels: they can be reopened, masked, reordered or removed at any time,
 * and nothing needs an Apply button. Only the tools that make new pixels
 * (Remove, Cutout, Crop, Enhance, Portrait blur) change the base photo.
 */
class EditorActivity : Desk() {

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_TOOL = "tool"
        const val EXTRA_DRAFT = "draft"
        private const val PICK_LAYER = 77
        private const val PICK_CUBE = 78
        const val MAX_PHOTOS = 12
        const val MAX_LAYERS = 30
    }

    lateinit var view: EditorView; private set
    private lateinit var rail: LinearLayout
    private lateinit var undoBtn: ImageView
    private lateinit var redoBtn: ImageView
    private lateinit var stripScroll: ScrollView
    private lateinit var strip: LinearLayout

    private var original: Bitmap? = null
    private var draftId: String? = null
    private var dirty = false
    var tool = "looks"; private set
    private lateinit var histDir: File
    private lateinit var history: History

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dressWindow()
        histDir = File(cacheDir, "hist-${System.currentTimeMillis()}").apply { mkdirs() }
        // Scratch folders of a session the system killed.
        cacheDir.listFiles()?.forEach { if (it.name.startsWith("hist-") && it != histDir && System.currentTimeMillis() - it.lastModified() > 86_400_000L) it.deleteRecursively() }
        val mem = ActivityManager.MemoryInfo().also { (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        history = History(histDir, (mem.totalMem / 14).coerceIn(120_000_000L, 700_000_000L))
        Ai.best = getSharedPreferences("editor", MODE_PRIVATE).getBoolean("best", true)
        buildUi()
        // After a rotation or a kill, the draft holds more than the photo that was picked.
        val draftExtra = savedInstanceState?.getString("draft") ?: intent.getStringExtra(EXTRA_DRAFT)
        val uriStr = intent.getStringExtra(EXTRA_URI)
        val start = (savedInstanceState?.getString("tool") ?: intent.getStringExtra(EXTRA_TOOL) ?: "looks").let { if (it == "view") "looks" else if (it == "filter") "looks" else it }
        runWork("Opening photo", onFail = { finish() }) {
            val d = draftExtra?.let { x -> Drafts.list(this).firstOrNull { it.id == x } }
            val w = d?.let { Drafts.loadWork(it) }
            if (d != null && w != null) {
                draftId = d.id
                val o = Drafts.loadOrig(d) ?: w
                val texts = Drafts.loadLayers(d); val players = Drafts.loadPlayers(d, this)
                runOnUiThread { open(w, o, players, texts, start) }
                return@runWork
            }
            val bmp = uriStr?.let { Photos.decode(this, Uri.parse(it)) }
            runOnUiThread { if (bmp != null) open(bmp, bmp, emptyList(), emptyList(), start) else { toast("Could not open that photo"); finish() } }
        }
    }

    private fun open(w: Bitmap, o: Bitmap, players: List<PLayer>, texts: List<TLayer>, start: String) {
        original = o; view.original = o
        view.pLayers.clear(); view.pLayers.addAll(players); view.layers.clear(); view.layers.addAll(texts)
        view.image = w
        view.brushRadiusImg = max(w.width, w.height) * 0.03f
        selectTool(start)
    }

    override fun onSaveInstanceState(s: Bundle) {
        super.onSaveInstanceState(s)
        draftId?.let { s.putString("draft", it) }; s.putString("tool", tool)
    }

    // ---------- UI ----------

    private fun buildUi() {
        val top = topBar("Candor") { exitEditor() }
        // Button families: History is one card; Before is its own; Save stands alone.
        val hist = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; background = cardBg(Pal.sunken, Pal.borderQuiet, 14); padAll(3, 3, 3, 3)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
        }
        undoBtn = iconBtn(R.drawable.ic_undo, "Undo") { undo() }; redoBtn = iconBtn(R.drawable.ic_redo, "Redo") { redo() }
        hist.addView(undoBtn); hist.addView(redoBtn); top.addView(hist)
        val before = iconBtn(R.drawable.ic_eye, "Hold to see the original", carded = true) {}
        (before.layoutParams as LinearLayout.LayoutParams).rightMargin = dp(8)
        before.setOnTouchListener { _, e ->
            when (e.actionMasked) { MotionEvent.ACTION_DOWN -> view.showOriginal = true; MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.showOriginal = false }
            true
        }
        top.addView(before)
        top.addView(saveBtn { selectTool("export") })

        view = EditorView(this)
        view.onLayerSelected = { if (tool == "text") showTextPanel() }
        view.onPLayerSelected = { if (tool == "layers") showLayersPanel() }
        view.onEditStart = { pushHistory() }
        view.onEditEnd = { changed -> if (changed) touched() else { history.drop(); refreshHistoryButtons() } }
        view.onLayerTransform = { if (tool == "layers" && layerTab == "place") showLayersPanel() }
        val canvas = FrameLayout(this).apply { background = cardBg(Pal.bgDeep, Pal.borderQuiet, 20) }
        canvas.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        strip = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(5, 6, 5, 1); clipChildren = false }
        stripScroll = ScrollView(this).apply { addView(strip); background = cardBg(Pal.card, Pal.borderQuiet, 14); isVerticalScrollBarEnabled = false; visibility = View.GONE }
        canvas.addView(stripScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply { setMargins(dp(8), dp(8), 0, dp(8)) })

        rail = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; padAll(2, 2, 2, 2) }
        layOut(top, canvas, strip(rail).apply { (layoutParams as LinearLayout.LayoutParams).setMargins(dp(10), dp(4), dp(10), 0) })
        refreshHistoryButtons()
    }

    private val tools = listOf(
        Triple("looks", "Looks", R.drawable.ic_tool_filter), Triple("adjust", "Adjust", R.drawable.ic_tool_adjust),
        Triple("layers", "Layers", R.drawable.ic_tool_layers), Triple("tap", "Select", R.drawable.ic_tool_tap),
        Triple("remove", "Remove", R.drawable.ic_tool_remove), Triple("cutout", "Cutout", R.drawable.ic_tool_cutout),
        Triple("blur", "Blur", R.drawable.ic_tool_blur), Triple("crop", "Crop", R.drawable.ic_tool_crop),
        Triple("text", "Text", R.drawable.ic_tool_text), Triple("move", "Move", R.drawable.ic_tool_move),
        Triple("enlarge", "Enhance", R.drawable.ic_tool_enlarge))

    private fun buildRail() {
        if (rail.childCount == 0) for ((id, label, icon) in tools) {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; padAll(4, 8, 4, 7); tag = id; contentDescription = label
                layoutParams = LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) }
                setOnClickListener { if (!working) selectTool(id) }
            }
            chip.addView(ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(23), dp(23)); setImageDrawable(resources.getDrawable(icon, theme)) })
            chip.addView(TextView(this).apply { text = label; textSize = 10.5f; gravity = Gravity.CENTER; typeface = Type.uiMedium; maxLines = 1; layoutParams = full(3) })
            rail.addView(chip)
        }
        for (i in 0 until rail.childCount) {
            val chip = rail.getChildAt(i) as LinearLayout; val sel = chip.tag == tool
            chip.isSelected = sel
            chip.background = pressBg(if (sel) Pal.accentSoft else Pal.bg, if (sel) Pal.accent else Pal.bg, 14)
            (chip.getChildAt(0) as ImageView).setColorFilter(if (sel) Pal.accentBright else Pal.textSecondary)
            (chip.getChildAt(1) as TextView).setTextColor(if (sel) Pal.accentBright else Pal.textSecondary)
            if (sel) rail.post { (rail.parent as? android.widget.HorizontalScrollView)?.let { s -> if (chip.left < s.scrollX || chip.right > s.scrollX + s.width) s.smoothScrollTo(chip.left - s.width / 2 + chip.width / 2, 0) } }
        }
    }

    fun selectTool(id: String) {
        if (view.image == null) return
        if (tool != id) leaveTool(tool)
        tool = id
        view.onStrokeEnd = null; view.onTapPoint = null; view.onCropChanged = null; view.onMoveChanged = null
        view.mode = when (id) {
            "remove" -> EditMode.REMOVE; "cutout" -> EditMode.CUTOUT; "tap", "blur" -> EditMode.TAP; "move" -> EditMode.MOVE
            "layers" -> EditMode.LAYERS; "crop" -> EditMode.CROP; "text" -> EditMode.TEXT; else -> EditMode.VIEW
        }
        panelRoom()
        showPanel()
        panelScroll.scrollTo(0, 0)
        buildRail(); refreshLayerStrip()
    }

    private fun showPanel() = when (tool) {
        "looks" -> showLooksPanel(); "adjust" -> showAdjustPanel(); "layers" -> showLayersPanel(); "tap" -> showTapPanel()
        "remove" -> showRemovePanel(); "cutout" -> showCutoutPanel(); "blur" -> showBlurPanel(); "crop" -> showCropPanel()
        "text" -> showTextPanel(); "move" -> showMovePanel(); "enlarge" -> showEnlargePanel(); else -> showExportPanel()
    }

    private fun leaveTool(id: String) {
        when (id) {
            "adjust", "looks" -> {
                // A recipe that ended up doing nothing leaves no layer behind.
                if (view.pLayers.removeAll { it.kind == Kind.ADJUST && it.alphaMask == null && it.grade?.isNeutral != false && it.id == madeHere }) { view.selectedPLayer = -1; view.refresh() }
                madeHere = null; adjustId = null
            }
            "cutout" -> view.setCut(null)
            "tap" -> { view.selectMask = null; view.taps.clear() }
            "blur" -> { blurPreview = null; view.taps.clear() }
            "remove" -> view.clearMask()
            "move" -> { view.moveScale = 1f; view.moveDx = 0f; view.moveDy = 0f; view.moveRot = 0f; view.moveGround = null }
            "crop" -> { view.cropAngle = 0f; view.cropRatio = null; view.image?.let { view.cropRect = RectF(0f, 0f, it.width.toFloat(), it.height.toFloat()) } }
            "layers" -> view.layerBrush = 0
        }
    }

    private fun touched() { dirty = true; refreshHistoryButtons(); refreshLayerStrip() }

    // ---------- looks ----------

    private var family = "All"
    private val lookThumbs = HashMap<String, Bitmap>()
    private var lookBase: Bitmap? = null
    private var lookRun = 0

    private val lookLayer: PLayer? get() = view.pLayers.lastOrNull { it.kind == Kind.ADJUST && it.lookId != null }

    private fun showLooksPanel() {
        val now = lookLayer
        panelStart("Looks", null, headBtn("Import") { pickCube() })
        val fams = listOf("All") + (if (Recipes.mine(this).isNotEmpty()) listOf("Mine") else emptyList()) + Looks.families
        if (family !in fams) family = "All"
        pickStrip(fams.map { it to it }, family) { family = it; showLooksPanel() }
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tiles = ArrayList<Pair<Tile, Look?>>()
        fun tile(key: String, name: String, look: Look?, chosen: Boolean) {
            val t = Tile(this, key, name, dp(84), dp(100)).apply { this.chosen = chosen; picture = lookThumbs[key]
                layoutParams = LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
                setOnClickListener { applyLook(look) }
                if (look?.family == "Mine") setOnLongClickListener { askForgetLook(look); true } }
            r.addView(t); tiles.add(t to look)
        }
        tile("none", "Original", null, now == null)
        for (l in Recipes.all(this)) if (family == "All" || l.family == family) tile(l.id, l.name, l, now?.lookId == l.id)
        val s = strip(r)
        s.setOnScrollChangeListener { _, x, _, _, _ -> lookScroll = x }
        put(s, 10)
        // Back where it was, unless the look in use would be out of sight.
        s.post { val c = tiles.firstOrNull { it.first.chosen }?.first; val see = c == null || (c.left >= lookScroll && c.right <= lookScroll + s.width)
            s.scrollTo(if (see) lookScroll else (c!!.left - s.width / 2 + c.width / 2).coerceAtLeast(0), 0) }
        if (now != null) {
            slide("Strength", 0, 100, now.opacity * 100 / 255, 100, onStart = { pushHistory() }, onDone = { touched(); view.refresh() }) { lookLayer?.opacity = it * 255 / 100; view.refresh(true) }
            row(btn("Edit recipe") { adjustId = now.id; val k = now.id; selectTool("adjust"); adjustId = k; showAdjustPanel() },
                btn("Mask it") { view.selectedPLayer = view.pLayers.indexOf(now); layerTab = "mask"; selectTool("layers") },
                btn("Save as mine") { ask("Name this look", now.name) { n -> val l = Recipes.keep(this, n, now.grade!!); now.lookId = l.id; now.name = n; family = "Mine"; lookScroll = 0; showLooksPanel(); toast("Saved to Mine") } })
        }
        fillThumbs(tiles)
    }
    private var lookScroll = 0

    /** Each tile shows this photo with that look: made on the worker, small, a few at a time. */
    private fun fillThumbs(tiles: List<Pair<Tile, Look?>>) {
        val s = view.scene() ?: return
        val run = ++lookRun
        val skip = lookLayer?.id
        quietly {
            val b = Compositor.thumb(Scene(s.base, s.layers.filter { it.id != skip }), 260)
            if (lookBase?.sameAs(b) != true) { lookBase = b; synchronized(lookThumbs) { lookThumbs.clear() } }
            for ((t, l) in tiles) {
                if (run != lookRun || isFinishing) return@quietly
                val done = synchronized(lookThumbs) { lookThumbs[t.key] } ?: (if (l == null) b else Develops.whole(b, l.grade)).also { synchronized(lookThumbs) { lookThumbs[t.key] = it } }
                runOnUiThread { t.picture = done }
            }
        }
    }

    private fun applyLook(l: Look?) {
        val now = lookLayer
        if (l == null) { if (now == null) return; pushHistory(); view.pLayers.remove(now); view.selectedPLayer = -1 }
        else if (now != null) { if (now.lookId == l.id) return; pushHistory(); now.grade = l.grade.copy(); now.lookId = l.id; now.name = l.name }
        else { if (full()) return; pushHistory(); addLayer(newAdjust(l.name, l.grade.copy()).apply { lookId = l.id }, select = false) }
        touched(); view.refresh(); showLooksPanel()
    }

    private fun askForgetLook(l: Look) = AlertDialog.Builder(this).setMessage("Remove ${l.name} from your looks? Photos already made with it keep it.")
        .setPositiveButton("Remove") { _, _ -> Recipes.forget(this, l.id); showLooksPanel() }.setNegativeButton("Keep", null).show()

    private fun pickCube() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }, PICK_CUBE)
    }

    private fun importCube(uri: Uri) = runWork("Reading the table") {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Table"
        val c = Cubes.import(this, uri, name)
        val l = Recipes.keep(this, c.name, Grade().apply { cube = c })
        runOnUiThread { family = "Mine"; lookScroll = 0; applyLook(l); showLooksPanel() }
    }

    // ---------- adjust ----------

    private var adjustId: Long? = null        // the layer whose recipe is open, or null for the whole picture
    private var madeHere: Long? = null
    private var adjustTab = "Light"
    private var curveCh = 0
    private var band = Band.ORANGE

    private fun newAdjust(name: String, g: Grade): PLayer {
        val b = view.image!!
        return PLayer(System.nanoTime(), name, Drafts.BLANK, Drafts.BLANK, null, b.width / 2f, b.height / 2f, 1f, 0f, kind = Kind.ADJUST, grade = g, lw = b.width, lh = b.height)
    }

    /** The layer the sliders act on. Whole-picture work goes to the plain Adjust layer nearest the top. */
    private fun adjustLayer(): PLayer? = adjustId?.let { k -> view.pLayers.firstOrNull { it.id == k } }
        ?: view.pLayers.lastOrNull { it.kind == Kind.ADJUST && it.lookId == null && it.alphaMask == null && !it.clip && !it.locked }

    /** For a change that is about to happen: remember, and make the layer if there is none yet. */
    private fun adjustStart(): Grade {
        pushHistory()
        val l = adjustLayer() ?: newAdjust("Adjust", Grade()).also { addLayer(it, select = false); madeHere = it.id; adjustId = it.id }
        // A look that is changed by hand is no longer that look.
        return l.grade ?: Grade().also { l.grade = it }
    }

    private fun adjustDone() { touched(); view.refresh() }

    private fun showAdjustPanel() {
        val l = adjustLayer(); val g = l?.grade ?: Grade()
        panelStart("Adjust", null, headBtn("Auto") { autoAdjust() }, headBtn("Reset") {
            val x = adjustLayer(); if (x?.grade?.isNeutral == false) { pushHistory(); x.grade = Grade(); adjustDone(); showAdjustPanel() } })
        val photos = view.pLayers.filter { it.kind == Kind.PHOTO }
        val masked = view.pLayers.filter { it.kind == Kind.ADJUST && (it.alphaMask != null || it.lookId != null) }
        if (photos.isNotEmpty() || masked.isNotEmpty()) {
            val base = view.pLayers.lastOrNull { it.kind == Kind.ADJUST && it.lookId == null && it.alphaMask == null && !it.clip && !it.locked }?.id
            pickStrip(listOf<Pair<Long?, String>>(base to "Whole picture") + (photos + masked).map { it.id to it.name }, l?.id ?: base) { adjustId = it; showAdjustPanel() }
        }
        pickStrip(listOf("Light", "Color", "Curves", "Mixer", "Grading", "Detail", "Effects").map { it to it + if (tabUsed(it, g)) " •" else "" }, adjustTab) { adjustTab = it; showAdjustPanel() }
        panelRoom(if (adjustTab == "Curves") 1.7f else 1f)
        section(if (l != null && l.kind == Kind.PHOTO) "$adjustTab · ${l.name}" else adjustTab)
        fun s(p: P, colors: IntArray? = null) = slide(p.label, p.min, p.max, g[p].toInt(), p.def.toInt(), colors, onStart = { adjustStart() }, onDone = { adjustDone() }) { v -> adjustLayer()?.grade?.set(p, v.toFloat()); view.refresh(true) }
        when (adjustTab) {
            "Light" -> listOf(P.EXPOSURE, P.CONTRAST, P.HIGHLIGHTS, P.SHADOWS, P.WHITES, P.BLACKS).forEach { s(it) }
            "Color" -> {
                s(P.TEMP, intArrayOf(Tracks.lch(0.68f, 0.12f, 250f), Pal.trackOff, Tracks.lch(0.78f, 0.13f, 75f)))
                s(P.TINT, intArrayOf(Tracks.lch(0.72f, 0.13f, 150f), Pal.trackOff, Tracks.lch(0.68f, 0.15f, 330f)))
                s(P.VIBRANCE); s(P.SATURATION)
            }
            "Curves" -> curves(g)
            "Mixer" -> mixer(g)
            "Grading" -> {
                val hues = Tracks.hues()
                for ((h, c) in listOf(P.SH_HUE to P.SH_SAT, P.MID_HUE to P.MID_SAT, P.HI_HUE to P.HI_SAT)) { s(h, hues); s(c) }
                s(P.BALANCE)
            }
            "Detail" -> { listOf(P.TEXTURE, P.CLARITY, P.DEHAZE, P.SHARPEN, P.DENOISE).forEach { s(it) }; note("Double tap the photo to zoom in; sharpness and noise only show their real size close up.") }
            "Effects" -> listOf(P.VIGNETTE, P.GRAIN, P.FADE, P.GLOW, P.HALATION).forEach { s(it) }
        }
    }

    private fun tabUsed(t: String, g: Grade): Boolean = when (t) {
        "Light" -> listOf(P.EXPOSURE, P.CONTRAST, P.HIGHLIGHTS, P.SHADOWS, P.WHITES, P.BLACKS).any { g[it] != 0f }
        "Color" -> listOf(P.TEMP, P.TINT, P.VIBRANCE, P.SATURATION).any { g[it] != 0f }
        "Curves" -> g.hasCurves; "Mixer" -> g.hasMix; "Grading" -> g[P.SH_SAT] + g[P.MID_SAT] + g[P.HI_SAT] > 0f
        "Detail" -> listOf(P.TEXTURE, P.CLARITY, P.DEHAZE, P.SHARPEN, P.DENOISE).any { g[it] != 0f }
        else -> listOf(P.VIGNETTE, P.GRAIN, P.FADE, P.GLOW, P.HALATION).any { g[it] != 0f }
    }

    private fun curves(g: Grade) {
        pickRow(listOf(0 to "All", 1 to "Red", 2 to "Green", 3 to "Blue"), curveCh) { curveCh = it; showAdjustPanel() }
        val ink = intArrayOf(Pal.accentBright, Color.parseColor("#E5746A"), Color.parseColor("#8CC58A"), Color.parseColor("#7FA9E0"))[curveCh]
        val hist = view.image?.let { b -> val t = Mips.fit(b, 200); val h = IntArray(64); val p = IntArray(t.width * t.height); t.getPixels(p, 0, t.width, 0, 0, t.width, t.height)
            for (c in p) h[(if (curveCh == 0) (Planes.luma(c) * 255).toInt() else (c ushr (24 - 8 * curveCh)) and 255) / 4]++; h }
        val cv = CurveView(this, g.curves[curveCh].toMutableList(), ink, hist)
        cv.onStart = { adjustStart() }; cv.onLive = { pts -> adjustLayer()?.grade?.curves?.set(curveCh, pts); view.refresh(true) }; cv.onDone = { adjustDone() }
        put(cv, 8)
        note("Tap the line to add a point, drag it, double tap a point to remove it.")
        if (g.curves[curveCh] != Grade.IDENTITY) row(btn("Straighten this curve") { adjustStart().curves[curveCh] = Grade.IDENTITY; adjustDone(); showAdjustPanel() })
    }

    private fun mixer(g: Grade) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (b in Band.values()) r.addView(swatch(Tracks.lch(0.70f, 0.14f, b.hue), b == band) { band = b; showAdjustPanel() }.apply { contentDescription = b.label })
        put(strip(r), 8)
        val i = band.ordinal * 3
        val tracks = listOf(intArrayOf(Tracks.lch(0.7f, 0.14f, band.hue - 32), Tracks.lch(0.7f, 0.14f, band.hue), Tracks.lch(0.7f, 0.14f, band.hue + 32)),
            intArrayOf(Tracks.lch(0.7f, 0f, band.hue), Tracks.lch(0.7f, 0.08f, band.hue), Tracks.lch(0.7f, 0.17f, band.hue)),
            intArrayOf(Tracks.lch(0.35f, 0.08f, band.hue), Tracks.lch(0.65f, 0.12f, band.hue), Tracks.lch(0.9f, 0.06f, band.hue)))
        listOf("Hue", "Strength", "Lightness").forEachIndexed { k, n ->
            slide("${band.label} ${n.lowercase()}", -100, 100, g.mix[i + k].toInt(), 0, tracks[k], onStart = { adjustStart() }, onDone = { adjustDone() }) { v -> adjustLayer()?.grade?.let { it.mix[i + k] = v.toFloat() }; view.refresh(true) }
        }
    }

    private fun autoAdjust() {
        val l = adjustLayer(); val s = view.scene() ?: return
        runWork("Reading the light") {
            val b = if (l?.kind == Kind.PHOTO) Mips.fit(l.bitmap, 400) else Compositor.thumb(Scene(s.base, s.layers.takeWhile { it.id != l?.id }), 400)
            val p = IntArray(b.width * b.height); b.getPixels(p, 0, b.width, 0, 0, b.width, b.height)
            val a = Auto.of(p)
            runOnUiThread {
                val g = adjustStart()
                for (x in listOf(P.EXPOSURE, P.CONTRAST, P.HIGHLIGHTS, P.SHADOWS, P.WHITES, P.BLACKS, P.VIBRANCE, P.CLARITY)) g[x] = a[x]
                adjustDone(); adjustTab = "Light"; showAdjustPanel()
            }
        }
    }

    // ---------- layers ----------

    var layerTab = "blend"

    private fun full(): Boolean {
        if (view.pLayers.size >= MAX_LAYERS) { toast("$MAX_LAYERS layers is the limit"); return true }
        return false
    }

    private fun addLayer(l: PLayer, select: Boolean = true) {
        // New layers go above the selected one, as in any layer stack; adjustments go on top.
        val at = if (l.kind != Kind.ADJUST && view.selectedPLayer in view.pLayers.indices) view.selectedPLayer + 1 else view.pLayers.size
        view.pLayers.add(at, l)
        if (select) view.selectedPLayer = at else if (view.selectedPLayer >= at) view.selectedPLayer++
    }

    private fun addMenu() = choose("Add a layer", listOf("Photo", "Adjustment", "Color", "Gradient", "Text")) { i ->
        when (i) {
            0 -> pickLayerPhoto()
            1 -> if (!full()) { pushHistory(); val l = newAdjust("Adjustment", Grade()); addLayer(l); touched(); selectTool("adjust"); adjustId = l.id; madeHere = l.id; showAdjustPanel() }
            2, 3 -> if (!full()) {
                pushHistory(); val b = view.image!!
                addLayer(PLayer(System.nanoTime(), if (i == 2) "Color" else "Gradient", Drafts.BLANK, Drafts.BLANK, null, b.width / 2f, b.height / 2f, 1f, 0f, kind = Kind.FILL,
                    mode = Mode.SOFT_LIGHT, opacity = 150, fill = if (i == 2) Paintwork(Pal.accent) else Paintwork(Color.parseColor("#F2B36B"), Color.parseColor("#233A66"), Paintwork.LINEAR), lw = b.width, lh = b.height))
                layerTab = "color"; touched(); view.refresh(); showLayersPanel()
            }
            4 -> { selectTool("text"); askText(null) }
        }
    }

    private fun pickLayerPhoto() {
        if (view.pLayers.count { it.kind == Kind.PHOTO } >= MAX_PHOTOS) { toast("$MAX_PHOTOS photo layers is the limit"); return }
        startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true); addCategory(Intent.CATEGORY_OPENABLE) }, PICK_LAYER)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        if (requestCode == PICK_CUBE) { data.data?.let { importCube(it) }; return }
        if (requestCode != PICK_LAYER) return
        val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
        val room = MAX_PHOTOS - view.pLayers.count { it.kind == Kind.PHOTO }
        runWork(if (uris.size > 1) "Adding layers" else "Adding layer") {
            val bs = uris.take(room).mapNotNull { Photos.decode(this, it, PLayer.MASK_MAX) }
            runOnUiThread { if (bs.isEmpty()) toast("Could not open that photo") else addPhotos(bs); if (uris.size > room) toast("$MAX_PHOTOS photo layers is the limit; the rest were left out") }
        }
    }

    fun addPhotos(bs: List<Bitmap>) {
        val base = view.image ?: return
        pushHistory()
        for ((i, b) in bs.withIndex()) {
            val scale = 0.7f * min(base.width / b.width.toFloat(), base.height / b.height.toFloat())
            val step = min(base.width, base.height) * 0.05f * i
            addLayer(PLayer(System.nanoTime(), "Photo ${view.pLayers.count { it.kind == Kind.PHOTO } + 1}", b, b, null, base.width / 2f + step, base.height / 2f + step, scale, 0f))
        }
        touched(); if (tool != "layers") selectTool("layers") else { view.refresh(); showLayersPanel() }
    }

    fun showLayersPanel() {
        refreshLayerStrip()
        val l = view.pLayers.getOrNull(view.selectedPLayer)
        if (l == null) {
            view.layerBrush = 0
            panelStart("Layers", null, headBtn("Add") { addMenu() })
            if (view.pLayers.isEmpty()) {
                note("Build a picture out of photos, adjustments, colors and text. Every layer can be masked, blended and moved, and the photo underneath stays as it is.")
                row(btn("Add a photo", true) { pickLayerPhoto() }, btn("Add something else") { addMenu() })
            } else {
                note("Tap a layer on the photo or in the column to work on it. Hold one in the column and drag to reorder.")
                row(btn("Add a photo", true) { pickLayerPhoto() }, btn("Flatten all") { flatten(view.pLayers.lastIndex) })
            }
            return
        }
        panelStart(l.name, null, headBtn("Rename") { ask("Layer name", l.name) { n -> pushHistory(); l.name = n; touched(); showLayersPanel() } }, headBtn("Add") { addMenu() })
        fun change(b: () -> Unit) { pushHistory(); b(); touched(); view.refresh(); showLayersPanel() }
        val tabs = when (l.kind) {
            Kind.PHOTO -> listOf("blend" to "Blend", "mask" to "Mask", "style" to "Style", "place" to "Place")
            Kind.FILL -> listOf("color" to "Color", "blend" to "Blend", "mask" to "Mask", "place" to "Order")
            Kind.ADJUST -> listOf("blend" to "Blend", "mask" to "Mask", "place" to "Order")
        }
        if (tabs.none { it.first == layerTab }) layerTab = tabs[0].first
        if (layerTab != "mask") view.layerBrush = 0
        pickRow(tabs, layerTab) { layerTab = it; if (it == "mask" && l.kind != Kind.PHOTO) view.layerBrush = 1; showLayersPanel(); view.refresh() }
        when (layerTab) {
            "color" -> fillTab(l, ::change)
            "blend" -> {
                section("Blend")
                pickStrip(Mode.values().map { it to it.label }, l.mode) { m -> change { l.mode = m } }
                slide("Opacity", 0, 100, Math.round(l.opacity / 2.55f), 100, onStart = { pushHistory() }, onDone = { touched(); view.refresh() }) { l.opacity = Math.round(it * 2.55f); view.refresh(true) }
                row(btn(if (l.visible) "Hide" else "Show") { change { l.visible = !l.visible } },
                    btn(if (l.clip) "Unclip" else "Clip to below") { if (!l.clip && view.selectedPLayer == 0) toast("This layer already sits on the photo") else change { l.clip = !l.clip } },
                    btn(if (l.kind == Kind.PHOTO) "Develop" else if (l.kind == Kind.ADJUST) "Edit recipe" else "Lock") {
                        if (l.kind == Kind.FILL) change { l.locked = !l.locked } else { selectTool("adjust"); adjustId = l.id; showAdjustPanel() } })
                if (l.bright != 0 || l.contrast != 0 || l.sat != 0) row(btn("Clear color from an older version") { change { l.bright = 0; l.contrast = 0; l.sat = 0 } })
            }
            "mask" -> maskTab(l, ::change)
            "style" -> {
                section("Shadow")
                fun s(n: String, v: Int, rest: Int, set: (Int) -> Unit) = slide(n, 0, 100, v, rest, onStart = { pushHistory() }, onDone = { touched(); view.refresh() }) { set(it); view.refresh(true) }
                s("Shadow", l.shadow, 0) { l.shadow = it }; s("Softness", l.shadowBlur, 30) { l.shadowBlur = it }; s("Distance", l.shadowDist, 20) { l.shadowDist = it }
                section("Outline")
                s("Outline", l.outline, 0) { l.outline = it }
                swatches(palette, l.outlineColor) { c -> change { l.outlineColor = c; if (l.outline == 0) l.outline = 30 } }
            }
            "place" -> placeTab(l, ::change)
        }
    }

    private val palette = listOf(Color.WHITE, Color.parseColor("#111111"), Color.parseColor("#D6B25E"), Color.parseColor("#F3E3C3"), Color.parseColor("#C96A5E"), Color.parseColor("#E5A0B4"),
        Color.parseColor("#6E8F7A"), Color.parseColor("#4B7A8C"), Color.parseColor("#9CC3E5"), Color.parseColor("#27364F"))

    private fun fillTab(l: PLayer, change: (() -> Unit) -> Unit) {
        val f = l.fill ?: Paintwork(Pal.accent)
        section("Color")
        pickRow(listOf(0 to "Solid", 1 to "Straight", 2 to "Round"), f.style) { s -> change { l.fill = f.copy(style = s, b = if (s != 0 && f.b == f.a) Color.parseColor("#233A66") else f.b) } }
        swatches(palette, f.a) { c -> change { l.fill = l.fill!!.copy(a = c, b = if (l.fill!!.style == 0) c else l.fill!!.b) } }
        if (f.style != 0) {
            section("Second color"); swatches(palette, f.b) { c -> change { l.fill = l.fill!!.copy(b = c) } }
            if (f.style == 1) slide("Angle", 0, 360, f.angle, 90, fmt = { "$it°" }, onStart = { pushHistory() }, onDone = { touched(); view.refresh() }) { l.fill = l.fill!!.copy(angle = it); view.refresh(true) }
        }
    }

    private fun brushSliders(soft: Boolean) {
        val side = max(view.image!!.width, view.image!!.height)
        slide("Brush size", 1, 100, (view.brushRadiusImg / side / 0.0012f).toInt().coerceIn(1, 100), 25) { view.brushRadiusImg = side * it * 0.0012f }
        if (soft) {
            slide("Softness", 0, 100, (view.brushSoft * 100).toInt(), 35) { view.brushSoft = it / 100f }
            slide("Flow", 5, 100, view.brushFlow * 100 / 255, 100) { view.brushFlow = it * 255 / 100 }
        }
    }

    private fun maskTab(l: PLayer, change: (() -> Unit) -> Unit) {
        section("Brush")
        val opts = if (l.kind == Kind.PHOTO) listOf(0 to "Move", 1 to "Hide", 2 to "Show") else listOf(1 to "Hide", 2 to "Show")
        if (l.kind != Kind.PHOTO && view.layerBrush == 0) view.layerBrush = 1
        pickRow(opts, view.layerBrush) { view.layerBrush = it; showLayersPanel(); view.invalidate() }
        if (view.layerBrush != 0) brushSliders(true)
        section("Whole mask")
        row(btn("Show all") { change { l.alphaMask = null; l.maskTouched() } },
            btn("Hide all") { change { l.alphaMask = l.newMask(false); l.maskTouched(); view.layerBrush = 2 } },
            btn("Invert") { change { Layers.invert(l) } })
        // For an adjustment the question is where it acts, so the photo below is what gets read.
        val src = if (l.kind == Kind.PHOTO) l.bitmap else view.image!!
        val ai = Pack.has(this, Pack.ISNET)
        fun cut(label: String, make: () -> Bitmap) { pushHistory(); runWork(label, onFail = { history.drop(); refreshHistoryButtons() }) { val m = make()
            runOnUiThread { if (l.kind == Kind.PHOTO) Layers.composeCut(l, m) else { l.alphaMask = m; l.maskTouched(); l.cx = view.image!!.width / 2f; l.cy = view.image!!.height / 2f; l.scale = view.image!!.width / l.lw.toFloat(); l.rotation = 0f; l.flipH = false }
                touched(); view.refresh(); showLayersPanel() } } }
        if (ai) row(btn("Subject", true) { cut("Finding the subject") { Ai.cutoutGeneral(this, src) } }, btn("Person") { if (Pack.has(this, Pack.MODNET)) cut("Finding the person") { Ai.cutoutPeople(this, src) } else needPack() })
        row(btn("Plain backdrop") { cut("Finding the backdrop") { Imaging.autoCutMask(src, 26) } },
            btn("Lights") { cut("Reading the light") { Layers.lightMask(src, true) } }, btn("Darks") { cut("Reading the light") { Layers.lightMask(src, false) } })
        if (!ai) note("Subject and Person arrive with the AI pack, on the home screen.")
        if (l.kind == Kind.PHOTO) slide("Feather edge", 0, 30, l.feather, 0, onStart = { pushHistory() }, onDone = { touched(); view.refresh() }) { l.feather = it; view.refresh(true) }
    }

    private fun needPack() = toast("That needs the AI pack, on the home screen")

    private fun placeTab(l: PLayer, change: (() -> Unit) -> Unit) {
        val i = view.selectedPLayer; val b = view.image!!
        if (l.kind == Kind.PHOTO) {
            section("Place")
            slide("Rotate", -180, 180, Math.round(l.rotation).let { var a = it % 360; if (a > 180) a -= 360; if (a < -180) a += 360; a }, 0, fmt = { "$it°" }, onStart = { pushHistory() }, onDone = { touched(); view.refresh() }) { l.rotation = it.toFloat(); view.refresh(true) }
            row(btn("Center") { change { l.cx = b.width / 2f; l.cy = b.height / 2f } },
                btn("Fit") { change { l.rotation = 0f; l.scale = min(b.width / l.lw.toFloat(), b.height / l.lh.toFloat()); l.cx = b.width / 2f; l.cy = b.height / 2f } },
                btn("Fill") { change { l.rotation = 0f; l.scale = max(b.width / l.lw.toFloat(), b.height / l.lh.toFloat()); l.cx = b.width / 2f; l.cy = b.height / 2f } })
            row(btn("Flip") { change { l.flipH = !l.flipH } }, btn(if (l.locked) "Unlock" else "Lock") { change { l.locked = !l.locked } }, btn("Duplicate") { if (!full()) change { addLayer(l.twin().apply { cx += b.width * 0.03f; cy += b.width * 0.03f }) } })
        }
        section("Order")
        row(btn("Down") { if (i > 0) change { view.pLayers.add(i - 1, view.pLayers.removeAt(i)); view.selectedPLayer = i - 1 } },
            btn("Up") { if (i < view.pLayers.lastIndex) change { view.pLayers.add(i + 1, view.pLayers.removeAt(i)); view.selectedPLayer = i + 1 } },
            btn("Delete") { change { view.pLayers.removeAt(i); view.selectedPLayer = min(i, view.pLayers.lastIndex) }; toast("${l.name} removed. Undo brings it back.") })
        row(btn("Flatten up to here") { flatten(i) }, *(if (l.kind != Kind.PHOTO) arrayOf<View>(btn("Duplicate") { if (!full()) change { addLayer(l.twin()) } }) else emptyArray()))
    }

    /** Press the photo and every layer up to [upTo] into one picture. */
    private fun flatten(upTo: Int) {
        if (upTo < 0) return
        pushHistory()
        val s = view.scene()!!
        runWork("Flattening", onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = Compositor.full(Scene(s.base, s.layers.take(upTo + 1)))
            runOnUiThread { repeat(upTo + 1) { view.pLayers.removeAt(0) }; view.selectedPLayer = -1; view.image = out; touched(); showPanel() }
        }
    }

    private var stripRun = 0
    private fun refreshLayerStrip() {
        strip.removeAllViews()
        val show = tool == "layers" && view.image != null
        stripScroll.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val run = ++stripRun
        strip.addView(TextView(this).apply {
            text = "+"; textSize = 20f; setTextColor(Pal.accentBright); gravity = Gravity.CENTER; contentDescription = "Add a layer"
            background = pressBg(Pal.sunken, Pal.border, 10); layoutParams = LinearLayout.LayoutParams(dp(50), dp(40)).apply { bottomMargin = dp(5) }
            setOnClickListener { addMenu() } })
        val jobs = ArrayList<Pair<ImageView, PLayer>>()
        for (i in view.pLayers.indices.reversed()) {
            val l = view.pLayers[i]
            val item = stripItem((if (l.clip) "↳ " else "") + l.name, view.selectedPLayer == i, l.visible) {
                if (view.selectedPLayer != i) { view.selectedPLayer = i; view.layerBrush = 0 }; view.refresh(); showLayersPanel() }
            jobs.add(item.getChildAt(0) as ImageView to l.snap())
            makeDraggable(item, i); strip.addView(item)
        }
        val base = stripItem("Photo", view.selectedPLayer == -1, true) { view.selectedPLayer = -1; view.layerBrush = 0; view.refresh(); showLayersPanel() }
        val img = view.image!!; val bv = base.getChildAt(0) as ImageView
        strip.addView(base)
        quietly {
            if (run != stripRun) return@quietly
            val bt = Mips.fit(img, 120); runOnUiThread { bv.setImageBitmap(bt) }
            for ((v, l) in jobs) { if (run != stripRun) return@quietly; val t = layerThumb(l, bt); runOnUiThread { v.setImageBitmap(t) } }
        }
    }

    private fun layerThumb(l: PLayer, base: Bitmap): Bitmap = when (l.kind) {
        Kind.PHOTO -> { val t = Imaging.copy(Mips.fit(l.pixels(), 120)); val m = l.cover()
            if (m == null) t else Imaging.applyAlphaMask(t, Bitmap.createScaledBitmap(m, t.width, t.height, true), clean = false) }
        Kind.ADJUST -> Develops.whole(base, l.grade ?: Grade())
        Kind.FILL -> { val b = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888); Compositor.view(Scene(b, listOf(PLayer(1, "", Drafts.BLANK, Drafts.BLANK, null, 24f, 24f, 1f, 0f, kind = Kind.FILL, fill = l.fill, lw = 48, lh = 48))), 1f, 0f, 0f, 48, 48) }
    }

    private fun stripItem(label: String, selected: Boolean, shown: Boolean, onClick: () -> Unit): LinearLayout {
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; padAll(3, 3, 3, 3); contentDescription = label + if (shown) "" else ", hidden"
            layoutParams = LinearLayout.LayoutParams(dp(50), ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) }
            background = pressBg(if (selected) Pal.accentSoft else Pal.sunken, if (selected) Pal.accent else Pal.borderQuiet, 10)
            setOnClickListener { onClick() }
        }
        item.addView(ImageView(this).apply { layoutParams = LinearLayout.LayoutParams(dp(42), dp(36)); scaleType = ImageView.ScaleType.CENTER_CROP; alpha = if (shown) 1f else 0.3f; background = cardBg(Pal.bgDeep, Pal.bgDeep, 6); clipToOutline = true })
        item.addView(TextView(this).apply { text = label; textSize = 8.5f; gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(if (selected) Pal.accentBright else Pal.textSecondary); layoutParams = full(1) })
        return item
    }

    /** Hold and drag a thumbnail to change the order. The stack is changed once, when the finger lifts. */
    private fun makeDraggable(item: View, index: Int) {
        var y0 = 0f; var on = false; var lastY = 0f
        fun target(): Int { val h = item.height + dp(5); return (index - Math.round((lastY - y0) / h)).coerceIn(0, view.pLayers.lastIndex) }
        item.setOnLongClickListener { on = true; stripScroll.requestDisallowInterceptTouchEvent(true); item.elevation = dp(6).toFloat(); item.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); true }
        item.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { y0 = e.rawY; lastY = e.rawY; on = false }
                MotionEvent.ACTION_MOVE -> if (on) { lastY = e.rawY; item.translationY = lastY - y0
                    val t = target(); val h = (item.height + dp(5)).toFloat()
                    for (k in view.pLayers.indices) if (k != index) strip.getChildAt(view.pLayers.lastIndex - k + 1)?.translationY = if (k in (index + 1)..t) h else if (k in t until index) -h else 0f }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (on) {
                    on = false; val t = target()
                    if (e.actionMasked == MotionEvent.ACTION_UP && t != index) { pushHistory(); view.pLayers.add(t, view.pLayers.removeAt(index)); view.selectedPLayer = t; touched(); view.refresh() }
                    strip.post { showLayersPanel() }
                    return@setOnTouchListener true
                }
            }
            on
        }
    }

    // ---------- select ----------

    private var tapKeep = true

    private fun showTapPanel() {
        if (!Pack.has(this, Pack.SAM_ENC) || !Pack.has(this, Pack.SAM_DEC)) {
            panelStart("Select", "Tap any person or object and Candor selects it. This needs the AI pack; download it from the home screen."); return
        }
        val sel = view.selectMask
        panelStart("Select", if (sel == null) "Tap the person or object you mean. The first tap reads the photo; every tap after that is quick." else null)
        if (sel != null) {
            pickRow(listOf(true to "Tap adds", false to "Tap takes away"), tapKeep) { tapKeep = it; showTapPanel() }
            if (view.taps.isNotEmpty()) pickStrip(listOf(0 to "Best guess", 1 to "Small part", 2 to "Larger part", 3 to "Whole thing"), tapReach) { tapReach = it; runSelect() }
            section("With the selection")
            row(btn("Adjust only this", true) { maskedAdjust(sel) }, btn("Lift to a layer") { liftSelection(sel) })
            row(btn("Remove it") { removeSelection(sel) }, btn("Cut out") { val m = sel; selectTool("cutout"); view.setCut(m); toast("Loaded in Cutout; press Apply cut") })
            row(btn("Invert") { view.selectMask = inverted(sel); view.invalidate(); showTapPanel() }, btn("Clear") { view.selectMask = null; view.taps.clear(); tapKeep = true; tapReach = 0; view.invalidate(); showTapPanel() })
        }
        view.onTapPoint = { pt ->
            if (view.taps.isEmpty()) tapReach = 0
            view.taps.add(pt to (tapKeep || view.taps.isEmpty()))
            runSelect { view.taps.removeLastOrNull(); view.invalidate() }
        }
    }

    /** 0 best guess, 1 to 3 from the smallest answer to the largest. */
    private var tapReach = 0

    private fun runSelect(onFail: () -> Unit = {}) {
        val src = view.image ?: return; val all = view.taps.toList(); val reach = tapReach
        if (all.isEmpty()) return
        runWork("Selecting", onFail = onFail) {
            val m = Ai.selectTaps(this, src, all, reach)
            runOnUiThread { view.selectMask = m; view.invalidate(); showTapPanel() }
        }
    }

    private fun inverted(m: Bitmap): Bitmap {
        val p = IntArray(m.width * m.height); m.getPixels(p, 0, m.width, 0, 0, m.width, m.height)
        for (i in p.indices) { val v = 255 - (p[i] and 255); p[i] = Color.rgb(v, v, v) }
        return Bitmap.createBitmap(p, m.width, m.height, Bitmap.Config.ARGB_8888)
    }

    private fun maskedAdjust(sel: Bitmap) {
        if (full()) return
        pushHistory()
        val l = newAdjust("Selection", Grade()).apply { alphaMask = sel }
        addLayer(l); touched(); selectTool("adjust"); adjustId = l.id; madeHere = null; showAdjustPanel()
    }

    /** Copy what is selected into its own photo layer, in the same place. */
    private fun liftSelection(sel: Bitmap) {
        if (full()) return
        val src = view.image!!
        pushHistory()
        runWork("Lifting", onFail = { history.drop(); refreshHistoryButtons() }) {
            val p = IntArray(sel.width * sel.height); sel.getPixels(p, 0, sel.width, 0, 0, sel.width, sel.height)
            var x0 = sel.width; var x1 = -1; var y0 = sel.height; var y1 = -1
            for (y in 0 until sel.height) for (x in 0 until sel.width) if (p[y * sel.width + x] and 255 > 12) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y }
            require(x1 >= 0) { "Nothing is selected" }
            val k = src.width / sel.width.toFloat()
            val l = (x0 * k).toInt(); val t = (y0 * k).toInt(); val w = min(src.width - l, ((x1 - x0 + 1) * k).toInt() + 1); val h = min(src.height - t, ((y1 - y0 + 1) * k).toInt() + 1)
            val m = Bitmap.createBitmap(sel, x0, y0, x1 - x0 + 1, y1 - y0 + 1)
            // The colours are cleaned once here; the mask stays editable on the layer.
            val crop = Bitmap.createBitmap(src, l, t, w, h)
            runOnUiThread {
                addLayer(PLayer(System.nanoTime(), "Lifted", crop, crop, Imaging.copy(m), l + w / 2f, t + h / 2f, 1f, 0f))
                touched(); layerTab = "blend"; selectTool("layers")
            }
        }
    }

    private fun removeSelection(sel: Bitmap) {
        val p = IntArray(sel.width * sel.height); sel.getPixels(p, 0, sel.width, 0, 0, sel.width, sel.height)
        for (i in p.indices) p[i] = ((p[i] and 255) shl 24) or 0xFFFFFF
        fillWith(Bitmap.createBitmap(p, sel.width, sel.height, Bitmap.Config.ARGB_8888), Pack.has(this, Pack.LAMA))
    }

    // ---------- remove ----------

    private var autoRemove = false

    private fun showRemovePanel() {
        val ai = Pack.has(this, Pack.LAMA)
        panelStart("Remove", "Paint over what should disappear. Two fingers zoom in on small marks.", headBtn("Clear") { view.clearMask() })
        section("Brush"); brushSliders(false)
        if (ai) row(btn("From nearby") { removePainted(false) }, btn("Remove it (AI)", true) { removePainted(true) })
        else row(btn("Remove it", true) { removePainted(false) })
        note(if (ai) "AI invents what was behind and suits people and objects. From nearby copies real texture around the mark and suits spots, wires and even ground."
            else "Fills with real texture from around the mark. The AI pack, on the home screen, adds a second way for large objects.")
        row(btn(if (autoRemove) "Remove on lift: on" else "Remove on lift: off") { autoRemove = !autoRemove; showRemovePanel() })
        view.onStrokeEnd = { if (autoRemove && view.maskHasPaint()) removePainted(ai) }
    }

    private fun removePainted(ai: Boolean) {
        if (!view.maskHasPaint()) { toast("Paint over something first"); return }
        fillWith(Imaging.copy(view.mask!!), ai)
    }

    private fun fillWith(m: Bitmap, ai: Boolean) {
        val src = view.image!!
        pushHistory()
        runWork("Removing", onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = if (ai) Ai.inpaintAi(this, src, m) else Imaging.inpaint(src, m)
            runOnUiThread { view.image = out; touched(); showPanel() }
        }
    }

    // ---------- cutout ----------

    private var cutTolerance = 22

    private fun showCutoutPanel() {
        val general = Pack.has(this, Pack.ISNET); val people = Pack.has(this, Pack.MODNET)
        panelStart("Cutout", null, headBtn("Start over") { view.setCut(null); view.ensureAlphaMask(); view.refresh(); showCutoutPanel() })
        if (general) row(btn("Subject", true) { cutWith("Cutting out") { Ai.cutoutGeneral(this, it) } }, btn("Person") { if (people) cutWith("Cutting out") { Ai.cutoutPeople(this, it) } else needPack() })
        if (general && Ai.bestCutout(this)) engineRow { showCutoutPanel() }
        if (!general) note("The one-tap cut arrives with the AI pack, on the home screen. Plain backdrop works without it.")
        section("Plain backdrop")
        slide("Reach", 3, 60, cutTolerance, 22, onDone = { v -> cutTolerance = v; cutWith("Finding the backdrop") { Imaging.autoCutMask(it, v) } }) {}
        section("Brush")
        pickRow(listOf(false to "Erase", true to "Bring back"), view.brushRestore) { view.brushRestore = it; showCutoutPanel() }
        brushSliders(true)
        section("Keep the cut")
        row(btn("As a layer") { cutToLayer() }, btn("Apply cut", true) { applyCut() })
    }

    private fun cutWith(label: String, make: (Bitmap) -> Bitmap) { val src = view.image!!; runWork(label) { val m = make(src); runOnUiThread { view.setCut(m) } } }

    private fun applyCut() {
        val m = view.alphaMask ?: run { toast("Cut something first"); return }
        val src = view.image!!; pushHistory()
        runWork("Cutting out", onFail = { history.drop(); refreshHistoryButtons() }) { val r = Imaging.applyAlphaMask(src, m); runOnUiThread { view.image = r; touched(); showCutoutPanel() } }
    }

    /** The subject on its own layer above the whole photo: blur, darken or replace what is behind it. */
    private fun cutToLayer() { val m = view.alphaMask ?: run { toast("Cut something first"); return }; view.selectMask = null; liftSelection(m) }

    // ---------- portrait blur ----------

    private var blurStrength = 50; private var blurShine = 55; private var focus: Float? = null
    private var blurPreview: Bitmap? = null; private var beforeBlur: Bitmap? = null

    private fun showBlurPanel() {
        if (!Pack.has(this, Pack.DEPTH)) { panelStart("Portrait blur", "The background melts away and the subject stays sharp. This needs the AI pack; download it from the home screen."); return }
        panelStart("Portrait blur", "Tap what should be sharp. Faces are found by themselves.")
        slide("Blur", 0, 100, blurStrength, 50, onDone = { blurStrength = it; blurNow(false) }) {}
        slide("Lights bloom", 0, 100, blurShine, 55, onDone = { blurShine = it; blurNow(false) }) {}
        row(btn("Preview") { blurNow(false) }, btn("Apply blur", true) { blurNow(true) })
        view.onTapPoint = { p -> val src = view.image!!; view.taps.clear(); view.taps.add(p to true)
            runWork("Finding the depth") { val f = Ai.depth(this, src).at(p.x, p.y); runOnUiThread { focus = f; blurNow(false) } } }
    }

    private fun blurNow(apply: Boolean) {
        val src = view.image!!; val s = blurStrength / 100f; val sh = blurShine / 100f; val f = focus
        if (apply) pushHistory()
        runWork(if (apply) "Blurring" else "Previewing", onFail = { if (apply) { history.drop(); refreshHistoryButtons() } }) {
            val d = Ai.depth(this, src); val fo = f ?: d.autoFocus
            val out = Ai.lensBlur(src, d, fo, s, sh, if (apply) 1800 else 900)
            runOnUiThread { if (apply) { focus = null; view.image = out; touched() } else showPreview(out) }
        }
    }

    private fun showPreview(b: Bitmap) {
        val iv = ImageView(this).apply { setImageBitmap(b); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER }
        AlertDialog.Builder(this).setTitle("Preview").setView(iv).setPositiveButton("Apply") { _, _ -> blurNow(true) }.setNegativeButton("Back", null).show()
    }

    // ---------- crop ----------

    private fun showCropPanel() {
        panelStart("Crop", null, headBtn("Reset") { view.cropAngle = 0f; view.frameTo(null); showCropPanel() })
        val b = view.image!!
        val rs = listOf<Pair<Float?, String>>(null to "Free", b.width / b.height.toFloat() to "Original", 1f to "1:1", 0.8f to "4:5", 0.75f to "3:4", 2 / 3f to "2:3", 9 / 16f to "9:16", 1.5f to "3:2", 4 / 3f to "4:3", 16 / 9f to "16:9", 2.35f to "2.35:1")
        pickStrip(rs, view.cropRatio) { r -> if (r == null) { view.cropRatio = null } else view.frameTo(r); showCropPanel() }
        section("Straighten")
        slide("Angle", -450, 450, Math.round(view.cropAngle * 10), 0, fmt = { String.format("%.1f°", it / 10f) }) { view.cropAngle = it / 10f }
        row(btn("Turn 90°") { rotate90() }, btn("Flip") { flipH() }, btn("Apply crop", true) { applyCrop() })
    }

    private fun turned(b: Bitmap, m: Matrix) = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true).let { if (it === b) Imaging.copy(b) else it }

    private fun rotate90() = reshape("Turning", Matrix().apply { postRotate(90f) }) { b ->
        for (t in view.layers) { val x = t.nx; t.nx = 1f - t.ny; t.ny = x; t.sizeFrac = t.sizeFrac * b.height / b.width; t.rotation = (t.rotation + 90f) % 360f }
        for (l in view.pLayers) { val x = b.height - l.cy; l.cy = l.cx; l.cx = x; l.rotation += 90f }
    }

    private fun flipH() = reshape("Flipping", Matrix().apply { postScale(-1f, 1f) }) { b ->
        for (t in view.layers) { t.nx = 1f - t.nx; t.rotation = -t.rotation }
        for (l in view.pLayers) { l.cx = b.width - l.cx; l.rotation = -l.rotation; l.flipH = !l.flipH }
    }

    private fun reshape(label: String, m: Matrix, move: (Bitmap) -> Unit) {
        pushHistory(); val b = view.image!!; val o = original
        runWork(label, onFail = { history.drop(); refreshHistoryButtons() }) {
            val n = turned(b, m); val no = if (o === b) n else o?.let { turned(it, m) }
            runOnUiThread { move(b); original = no; view.original = no; view.image = n; view.frameTo(null); touched(); showCropPanel() }
        }
    }

    private fun applyCrop() {
        val r = RectF(view.cropRect ?: return); val b = view.image!!; val a = view.cropAngle; val o = original
        val l = Math.round(r.left); val t = Math.round(r.top); val w = Math.round(r.width()).coerceAtLeast(1); val h = Math.round(r.height()).coerceAtLeast(1)
        if (a == 0f && l == 0 && t == 0 && w == b.width && h == b.height) { toast("The frame already holds the whole photo"); return }
        pushHistory()
        runWork("Cropping", onFail = { history.drop(); refreshHistoryButtons() }) {
            val m = Matrix().apply { postRotate(a, b.width / 2f, b.height / 2f); postTranslate(-l.toFloat(), -t.toFloat()) }
            fun cut(x: Bitmap): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { out ->
                out.setHasAlpha(x.hasAlpha()); Canvas(out).drawBitmap(x, m, Paint(Paint.FILTER_BITMAP_FLAG)) }
            val n = cut(b)
            // Before and after stay lined up while the original still has the photo's shape.
            val no = if (o === b) n else if (o != null && o.width == b.width && o.height == b.height) cut(o) else o
            runOnUiThread {
                fun at(x: Float, y: Float) = floatArrayOf(x, y).also { m.mapPoints(it) }
                view.layers.replaceAll { x -> val p = at(x.nx * b.width, x.ny * b.height); x.copy(nx = p[0] / w, ny = p[1] / h, sizeFrac = x.sizeFrac * b.height / h, rotation = x.rotation + a) }
                view.layers.removeAll { it.nx !in -0.1f..1.1f || it.ny !in -0.1f..1.2f }
                for (x in view.pLayers) { val p = at(x.cx, x.cy); x.cx = p[0]; x.cy = p[1]; x.rotation += a }
                view.pLayers.removeAll { x -> x.kind == Kind.PHOTO && run { val q = RectF(0f, 0f, x.lw.toFloat(), x.lh.toFloat()); x.matrix().mapRect(q); !RectF.intersects(q, RectF(0f, 0f, w.toFloat(), h.toFloat())) } }
                view.selectedPLayer = -1; view.selectedLayer = -1
                original = no; view.original = no
                view.image = n; view.cropAngle = 0f; view.frameTo(null); touched(); showCropPanel()
            }
        }
    }

    // ---------- text ----------

    private fun showTextPanel() {
        val t = view.layers.getOrNull(view.selectedLayer)
        panelStart("Text", if (t == null) "Add words, then drag them on the photo." else null, *(if (t != null) arrayOf<View>(headBtn("Add") { askText(null) }) else emptyArray()))
        if (t == null) { row(btn("Add text", true) { askText(null) }); return }
        fun change(b: () -> Unit) { pushHistory(); b(); touched(); view.invalidate(); showTextPanel() }
        fun s(n: String, lo: Int, hi: Int, v: Int, rest: Int, f: ((Int) -> String)? = null, set: (Int) -> Unit) = slide(n, lo, hi, v, rest, null, f, onStart = { pushHistory() }, onDone = { touched() }) { set(it); view.invalidate() }
        pickStrip(Texts.fonts.mapIndexed { i, f -> i to f.name }, t.font) { i -> change { t.font = i } }
        section("Size and place")
        s("Size", 1, 100, ((t.sizeFrac - 0.012f) / 0.0030f).toInt().coerceIn(1, 100), 20) { t.sizeFrac = 0.012f + it * 0.0030f }
        s("Rotate", -180, 180, Math.round(t.rotation).let { if (it > 180) it - 360 else it }, 0, { "$it°" }) { t.rotation = it.toFloat() }
        s("Opacity", 0, 100, t.opacity * 100 / 255, 100) { t.opacity = it * 255 / 100 }
        section("Color"); swatches(palette, t.color) { c -> change { t.color = c } }
        s("Outline", 0, 100, t.outline, 0) { t.outline = it }
        section("Behind the words")
        pickRow(listOf(0 to "Shadow", 1 to "Nothing", 2 to "Plate"), if (t.plate != 0) 2 else if (t.shadow) 0 else 1) { k -> change { t.shadow = k == 0; t.plate = if (k == 2) 0xCC111111.toInt() else 0 } }
        if (t.plate != 0) swatches(palette, t.plate or 0xFF000000.toInt()) { c -> change { t.plate = c } }
        row(btn("Edit words") { askText(view.selectedLayer) }, btn("Duplicate") { change { view.layers.add(t.copy(ny = (t.ny + 0.08f).coerceAtMost(1f))); view.selectedLayer = view.layers.lastIndex } },
            btn("Delete") { change { view.layers.remove(t); view.selectedLayer = -1 } })
    }

    private fun askText(i: Int?) = ask(if (i == null) "Add text" else "Edit text", i?.let { view.layers[it].text } ?: "", lines = true) { s ->
        if (i != null && view.layers.getOrNull(i)?.text == s) return@ask
        pushHistory()
        if (i != null) view.layers[i].text = s else { view.layers.add(TLayer(s, 0.5f, 0.5f, 0.07f, Color.WHITE)); view.selectedLayer = view.layers.lastIndex }
        touched(); view.invalidate(); if (tool == "text") showTextPanel()
    }

    // ---------- move ----------

    private fun showMovePanel() {
        val alpha = view.image?.hasAlpha() == true && Imaging.hasTransparency(view.image!!)
        panelStart("Move", if (alpha) "Drag the subject; two fingers size and turn it. Choose what goes behind." else "Drag the photo inside its frame; two fingers size and turn it.",
            headBtn("Reset") { view.moveScale = 1f; view.moveDx = 0f; view.moveDy = 0f; view.moveRot = 0f; view.moveGround = null; view.refresh(); showMovePanel() })
        section("Place")
        slide("Size", 10, 300, (view.moveScale * 100).toInt(), 100, fmt = { "$it%" }, onDone = { view.refresh() }) { view.moveScale = it / 100f; view.refresh(true) }
        slide("Turn", -180, 180, Math.round(view.moveRot), 0, fmt = { "$it°" }, onDone = { view.refresh() }) { view.moveRot = it.toFloat(); view.refresh(true) }
        section("Behind")
        pickRow(listOf(false to "Clear", true to "Color"), view.moveGround != null) { view.moveGround = if (it) Color.WHITE else null; showMovePanel() }
        if (view.moveGround != null) swatches(palette, view.moveGround) { view.moveGround = it; showMovePanel() }
        row(btn("Apply", true) { applyMove() })
        view.onMoveChanged = { showMovePanel() }
    }

    private fun applyMove() {
        val src = view.image!!; val m = view.moveMatrix(src); val bg = view.moveGround
        pushHistory()
        runWork("Moving", onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = Compositor.full(Scene(src, basePlace = m, ground = bg))
            runOnUiThread { view.image = out; view.moveGround = null; touched(); showMovePanel() }
        }
    }

    // ---------- enhance: noise and size ----------

    /** One choice for every tool that has two engines; it is remembered. */
    private fun engineRow(again: () -> Unit) = pickRow(listOf(true to "Best", false to "Quick"), Ai.best) { Ai.best = it; getSharedPreferences("editor", MODE_PRIVATE).edit().putBoolean("best", it).apply(); again() }

    /** The photo before and after cleaning, so the strength can move without running the model again. */
    private var cleaned: Triple<Bitmap, Bitmap, Bitmap>? = null
    private var cleanBy = 80

    private fun showEnlargePanel() {
        val b = view.image!!
        if (!Pack.has(this, Pack.REALESR)) { panelStart("Enhance", "Takes the noise out of dark photos and makes small ones large. This needs the AI pack; download it from the home screen."); return }
        panelStart("Enhance", null)
        if (Pack.allReady(this, Pack.BEST)) engineRow { showEnlargePanel() }
        section("Noise")
        val c = cleaned?.takeIf { it.third === b }
        if (c == null) { cleaned = null; row(btn("Clean the noise", true) { cleanNoise() }) }
        else slide("Strength", 0, 100, cleanBy, 80, onDone = { v -> cleanBy = v; mixClean(c.first, c.second) }) {}
        section("Size, now ${b.width} x ${b.height}")
        fun size(f: Int): String { val k = min(1f, Ai.upscaleLimit(f) / max(b.width, b.height).toFloat()); return "${(b.width * k).toInt() * f} x ${(b.height * k).toInt() * f}" }
        val can = listOf(2, 4).filter { f -> max(b.width, b.height) < 4096 && min(1f, Ai.upscaleLimit(f) / max(b.width, b.height).toFloat()) * f > 1.05f }
        if (can.isEmpty()) note("This photo is already as large as Candor can make it.")
        else { row(*can.map { f -> btn("${f}x, ${size(f)}") { enlarge(f) } }.toTypedArray()); note("Enlarging redraws detail, so faces and small print can change; check them close up.") }
    }

    private fun cleanNoise() {
        val src = view.image!!; pushHistory()
        runWork("Cleaning", canStop = true, onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = Ai.clean(this, src) { done, all -> sayProgress("Cleaning, $done of $all"); !stopped }
            val mixed = out?.let { Imaging.mix(src, it, cleanBy / 100f) }
            runOnUiThread {
                if (out == null) { history.drop(); refreshHistoryButtons(); toast("Stopped; the photo is as it was") }
                else { cleaned = Triple(src, out, mixed!!); view.image = mixed; touched(); showEnlargePanel() }
            }
        }
    }

    private fun mixClean(from: Bitmap, clean: Bitmap) {
        val t = cleanBy
        runWork("Mixing") { val m = Imaging.mix(from, clean, t / 100f); runOnUiThread { view.image = m; cleaned = Triple(from, clean, m); touched(); showEnlargePanel() } }
    }

    private fun enlarge(f: Int) {
        val src = view.image!!; pushHistory(); cleaned = null
        runWork("Enlarging", canStop = true, onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = Ai.upscale(this, src, f) { done, all -> sayProgress("Enlarging, $done of $all"); !stopped }
            runOnUiThread {
                if (out == null) { history.drop(); refreshHistoryButtons(); toast("Stopped; the photo is as it was"); return@runOnUiThread }
                // Layers live in photo pixels: they grow with the photo.
                val k = out.width / src.width.toFloat()
                for (l in view.pLayers) { l.cx *= k; l.cy *= k; l.scale *= k }
                view.brushRadiusImg *= k
                view.image = out; touched(); showEnlargePanel(); toast("Now ${out.width} x ${out.height}")
            }
        }
    }

    // ---------- history ----------

    private fun state() = EditorState(view.image!!, original, view.pLayers.map { it }, view.layers.map { it }, view.selectedPLayer)

    private fun pushHistory() {
        if (view.image == null) return
        history.push(state()); refreshHistoryButtons()
        val live = state(); quietly { history.trim(live) }
    }

    private fun restore(s: EditorState) {
        original = s.original; view.original = s.original
        view.pLayers.clear(); view.pLayers.addAll(s.layers); view.layers.clear(); view.layers.addAll(s.texts)
        view.selectedPLayer = if (s.selected in s.layers.indices) s.selected else -1
        if (view.selectedLayer !in s.texts.indices) view.selectedLayer = -1
        if (view.image !== s.base) view.image = s.base else view.refresh()
        dirty = true; refreshHistoryButtons(); refreshLayerStrip(); showPanel()
    }

    fun undo() { if (working || !history.canUndo) return; val now = state(); runWork("Undo") { val s = history.undo(now); runOnUiThread { s?.let { restore(it) } } } }
    fun redo() { if (working || !history.canRedo) return; val now = state(); runWork("Redo") { val s = history.redo(now); runOnUiThread { s?.let { restore(it) } } } }

    private fun refreshHistoryButtons() { undoBtn.alpha = if (history.canUndo) 1f else 0.35f; redoBtn.alpha = if (history.canRedo) 1f else 0.35f }

    // ---------- export / drafts / exit ----------

    private var outFormat: Photos.Format? = null; private var outSide = 0; private var outQuality = 95

    private fun showExportPanel() {
        val b = view.image!!
        val clear = Imaging.hasTransparency(b)
        val f = outFormat ?: if (clear) Photos.Format.PNG else Photos.Format.JPEG
        panelStart("Save", "The photo goes to your gallery, in the Candor folder. The draft stays here, with every layer.")
        section("Format")
        pickRow(Photos.Format.values().map { it to it.label }, f) { outFormat = it; showExportPanel() }
        if (clear && f == Photos.Format.JPEG) note("JPEG cannot be see-through: the empty part will be saved white.")
        if (f != Photos.Format.PNG) slide("Quality", 50, 100, outQuality, 95) { outQuality = it }
        section("Size")
        val side = max(b.width, b.height)
        val opts = listOf(0 to "Full", 2048 to "2048", 1440 to "1440", 1080 to "1080").filter { it.first == 0 || it.first < side }
        if (opts.none { it.first == outSide }) outSide = 0
        pickRow(opts, outSide) { outSide = it; showExportPanel() }
        val k = if (outSide == 0) 1f else outSide / side.toFloat()
        row(btn("Save ${Math.round(b.width * k)} x ${Math.round(b.height * k)}", true) { export(f) })
    }

    private fun export(f: Photos.Format) {
        if (Photos.needsGrant(this)) { requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 41); toast("Allow storage once, then press Save again"); return }
        val s = Scene(view.image!!, view.pLayers.map { it.snap() }, view.layers.map { it.copy() }); val side = outSide; val q = outQuality
        runWork("Saving your photo") {
            var out = Compositor.full(s)
            if (side > 0) out = Mips.fit(out, side)
            if (f == Photos.Format.JPEG && out.hasAlpha()) out = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888).also { val c = Canvas(it); c.drawColor(Color.WHITE); c.drawBitmap(out, 0f, 0f, null) }
            val uri = Photos.save(this, out, "Candor_${System.currentTimeMillis()}", f, q)
            val size = "${out.width} x ${out.height}"
            runOnUiThread { if (uri != null) Photos.savedDialog(this, "Photo saved", "In your gallery, in the Candor folder, at $size.", listOf(uri), f.mime) else toast("Save failed") }
        }
    }

    private fun saveDraftNow() {
        val img = view.image ?: return; val orig = original ?: return
        val texts = view.layers.map { it.copy() }; val players = view.pLayers.map { it.snap() }
        // The id is fixed here, on the UI thread, before the write is queued.
        val id = draftId ?: System.currentTimeMillis().toString().also { draftId = it }
        val app = applicationContext
        quietly { try { Drafts.save(app, id, img, orig, texts, players) } catch (e: Throwable) { /* the last good draft stays */ } }
    }

    private fun exitEditor() {
        if (view.image != null && (dirty || draftId == null)) { saveDraftNow(); dirty = false; toast("Draft saved") }
        finish()
    }

    @Deprecated("Deprecated in Java") override fun onBackPressed() { if (tool == "export") selectTool("looks") else exitEditor() }

    override fun onPause() { super.onPause(); if (dirty) { saveDraftNow(); dirty = false } }

    override fun onDestroy() {
        // Queued draft writes finish on their own thread; then the scratch folder goes.
        val dir = histDir; quietly { dir.deleteRecursively() }
        super.onDestroy()
    }
}
