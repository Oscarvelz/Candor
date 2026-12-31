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
import com.oscarvelz.candor.engine.By
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.Guide
import com.oscarvelz.candor.engine.Join
import com.oscarvelz.candor.engine.Look
import com.oscarvelz.candor.engine.Looks
import com.oscarvelz.candor.engine.MaskSet
import com.oscarvelz.candor.engine.Mode
import com.oscarvelz.candor.engine.P
import com.oscarvelz.candor.engine.Frame4
import com.oscarvelz.candor.engine.Col
import com.oscarvelz.candor.engine.Lut
import com.oscarvelz.candor.engine.Share
import com.oscarvelz.candor.engine.Part
import com.oscarvelz.candor.engine.Placing
import com.oscarvelz.candor.engine.Planes
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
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
        private const val SAVE_LOOKS = 79
        private const val PICK_MATCH = 80
        const val MAX_PHOTOS = 12
        const val MAX_LAYERS = 30
    }

    lateinit var view: EditorView; private set
    private lateinit var rail: LinearLayout
    private lateinit var undoBtn: ImageView
    private lateinit var redoBtn: ImageView
    private lateinit var stripScroll: ScrollView
    private lateinit var strip: LinearLayout

    /** The full photo and the frame on it. What is on screen, view.image, is always made from this. */
    private lateinit var ground: Ground
    /** The photo exactly as it came in. */
    private var first: Bitmap? = null
    private lateinit var shelf: Shelf
    private var versions: List<Drafts.Version> = emptyList()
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
        val start = (savedInstanceState?.getString("tool") ?: intent.getStringExtra(EXTRA_TOOL) ?: "looks").let { if (it == "view") "looks" else if (it == "filter") "looks" else if (it == "tap") "mask" else it }
        val uri = uriStr?.let { Uri.parse(it) }
        runWork("Opening photo", onFail = { finish() }) {
            val d = draftExtra?.let { x -> Drafts.list(this).firstOrNull { it.id == x } }
            if (d != null && openDraft(d, start)) return@runWork
            val from = if (d == null && uri != null) Drafts.ofExport(this, uri) else null
            runOnUiThread { if (from != null) askWhich(from, uri!!, start) else if (uri == null) { toast("Could not open that photo"); finish() } else runWork("Opening photo", onFail = { finish() }) { openPhoto(uri, start) } }
        }
    }

    /** The picked file was made by Candor: going on from it would press a second JPEG on top of the first. */
    private fun askWhich(d: Drafts.Draft, uri: Uri, start: String) = AlertDialog.Builder(this).setTitle("You made this photo here")
        .setMessage("Its draft is still on this phone. Go on from the draft and nothing is lost: every edit can still be changed. Opened as a photo, it starts from the saved file, and saving it as JPEG again loses a little more.")
        .setPositiveButton("Open the draft") { _, _ -> runWork("Opening the draft", onFail = { finish() }) { if (!openDraft(d, start)) openPhoto(uri, start) } }
        .setNegativeButton("Open the photo") { _, _ -> runWork("Opening photo", onFail = { finish() }) { openPhoto(uri, start) } }
        .setOnCancelListener { finish() }.show().let { }

    private fun openDraft(d: Drafts.Draft, start: String): Boolean {
        val sh = Shelf(d.dir, applicationContext); val o = Drafts.open(this, d, sh, history) ?: return false
        o.state.base
        runOnUiThread { draftId = d.id; shelf = sh; history.shelf = sh; versions = o.versions; first = o.first; show(o.state); view.brushRadiusImg = max(o.state.base.width, o.state.base.height) * 0.03f; selectTool(start) }
        return true
    }

    private fun openPhoto(uri: Uri, start: String) {
        // The picked file itself is kept in the draft: every later opening starts from the same bytes.
        val id = System.currentTimeMillis().toString(); val dir = File(Drafts.root(this), id).apply { mkdirs() }
        val sh = Shelf(dir, applicationContext); val f = File(dir, "source")
        contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { i.copyTo(it, 1 shl 16) } }
        val raw = try { sh.rawFile() } catch (e: Exception) { null }
        // The camera's own picture is there at once; the RAW behind it takes a moment.
        if (raw != null) RawFile.preview(f, 1600)?.let { runOnUiThread { view.image = it }; sayProgress("Developing the RAW") }
        val dev = raw?.start(); val b = try { if (dev != null) sh.develop(dev) else Photos.decode(this, Uri.fromFile(f)) } catch (e: java.io.IOException) { null }
        if (b == null) { dir.deleteRecursively(); runOnUiThread { toast("Could not open that photo"); finish() }; return }
        if (raw == null) sh.knowSource(b); val old = if (raw != null) RawFile.preview(f) ?: b else b
        val whole = if (raw == null) Photos.size(this, Uri.fromFile(f)) else if (raw.halved) raw.width * 2 to raw.height * 2 else null
        runOnUiThread {
            draftId = id; shelf = sh; history.shelf = sh; first = old; show(EditorState(Ground(b, dev = dev), emptyList(), emptyList(), -1)); view.brushRadiusImg = max(b.width, b.height) * 0.03f; selectTool(start)
            if (whole != null && whole.first > max(b.width, b.height)) toast("Opened at ${b.width} x ${b.height}, the most this phone's memory allows")
        }
    }

    /** Put a moment of the document on screen. Its picture must be ready: ask for [EditorState.base] off the UI thread first. */
    private fun show(s: EditorState) {
        ground = s.ground; folded = null; view.standIn = null
        view.pLayers.clear(); view.pLayers.addAll(s.layers); view.layers.clear(); view.layers.addAll(s.texts)
        view.selectedPLayer = if (s.selected in s.layers.indices) s.selected else -1
        if (view.selectedLayer !in s.texts.indices) view.selectedLayer = -1
        if (view.image !== s.base) view.image = s.base else view.refresh()
        freshBefore()
    }

    /** A RAW photo is compared with the camera's own JPEG, which is a few pixels smaller than what the sensor holds. */
    private fun firstWidth(f: Bitmap): Int = try { shelf.rawFile()?.width ?: f.width } catch (e: Exception) { f.width }

    private fun freshBefore() { val f = first ?: return; val g = ground; view.original = null; quietly { val o = Frames.before(f, g, firstWidth(f)); runOnUiThread { if (g === ground) view.original = o } } }

    /** New pixels from a tool: back into the full photo where they fit, then on screen. Call off the UI thread. */
    private fun land(after: Bitmap, placed: Matrix? = null, then: () -> Unit) {
        val g = if (placed == null) Frames.putBack(ground, view.image!!, after)
            else Ground(after, Crop(after.width, after.height), Matrix(ground.link).apply { postConcat(ground.crop.matrix()); postConcat(placed) })
        val b = Frames.render(g.raw, g.crop)
        runOnUiThread { ground = g; view.image = b; freshBefore(); touched(); then() }
    }

    override fun onSaveInstanceState(s: Bundle) {
        super.onSaveInstanceState(s)
        draftId?.let { s.putString("draft", it) }; s.putString("tool", tool)
    }

    // ---------- UI ----------

    private fun buildUi() {
        val top = topBar("") { exitEditor() }
        // Button families: History is one card; Before is its own; Save stands alone.
        val hist = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; background = cardBg(Pal.sunken, Pal.borderQuiet, 14); padAll(3, 3, 3, 3)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
        }
        undoBtn = iconBtn(R.drawable.ic_undo, "Undo") { undo() }; redoBtn = iconBtn(R.drawable.ic_redo, "Redo") { redo() }
        hist.addView(undoBtn); hist.addView(redoBtn); hist.addView(iconBtn(R.drawable.ic_history, "History") { if (!working && view.image != null) selectTool(if (tool == "history") "looks" else "history") }); top.addView(hist)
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
        Triple("mask", "Mask", R.drawable.ic_tool_mask), Triple("layers", "Layers", R.drawable.ic_tool_layers),
        Triple("remove", "Remove", R.drawable.ic_tool_remove), Triple("cutout", "Cutout", R.drawable.ic_tool_cutout),
        Triple("blur", "Blur", R.drawable.ic_tool_blur), Triple("crop", "Crop", R.drawable.ic_tool_crop),
        Triple("text", "Text", R.drawable.ic_tool_text), Triple("move", "Move", R.drawable.ic_tool_move),
        Triple("enlarge", "Enhance", R.drawable.ic_tool_enlarge))

    private fun buildRail() {
        if (rail.childCount == 0) for ((id, label, icon) in tools) {
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; padAll(4, 8, 4, 7); tag = id; contentDescription = label
                layoutParams = LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) }
                setOnClickListener { if (!working) { if (tool == id && !wide) foldPanel(panelScroll.visibility == View.VISIBLE) else selectTool(id) } }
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

    /** The open tool pressed again puts its panel away, so the photo gets the room; once more brings it back. */
    private fun foldPanel(away: Boolean) { panelScroll.visibility = if (away) View.GONE else View.VISIBLE
        val p = getSharedPreferences("ui", MODE_PRIVATE); if (away && p.getInt("fold", 0) < 2) { p.edit().putInt("fold", p.getInt("fold", 0) + 1).apply(); toast("Tap the tool again to bring its panel back") } }

    fun selectTool(id: String) {
        if (view.image == null) return
        if (panelScroll.visibility != View.VISIBLE) foldPanel(false)
        if (tool != id) leaveTool(tool)
        tool = id
        view.onPenSeen = { showPanel() }; view.onPieceChanged = { if (tool == "mask") showMaskPanel() }
        view.pickOnce = null; view.onStrokeEnd = null; view.onTapPoint = null; view.onCropChanged = null; view.onMoveChanged = null
        view.mode = when (id) {
            "remove" -> EditMode.REMOVE; "cutout" -> EditMode.CUTOUT; "mask" -> EditMode.MASK; "blur" -> EditMode.TAP; "move" -> EditMode.MOVE
            "layers" -> EditMode.LAYERS; "crop" -> EditMode.CROP; "text" -> EditMode.TEXT; else -> EditMode.VIEW
        }
        panelRoom()
        showPanel()
        panelScroll.scrollTo(0, 0)
        buildRail(); refreshLayerStrip()
        if (id == "crop" && folded == null) unfold()
    }

    private fun showPanel() = when (tool) {
        "looks" -> showLooksPanel(); "adjust" -> showAdjustPanel(); "layers" -> showLayersPanel(); "mask" -> showMaskPanel()
        "remove" -> showRemovePanel(); "cutout" -> showCutoutPanel(); "blur" -> showBlurPanel(); "crop" -> showCropPanel()
        "text" -> showTextPanel(); "move" -> showMovePanel(); "enlarge" -> showEnlargePanel(); "history" -> showHistoryPanel(); else -> showExportPanel()
    }

    private fun leaveTool(id: String) {
        when (id) {
            "adjust", "looks" -> {
                // A recipe that ended up doing nothing leaves no layer behind.
                if (view.pLayers.removeAll { it.kind == Kind.ADJUST && it.mask == null && it.grade?.isNeutral != false && it.id == madeHere }) { view.selectedPLayer = -1; view.refresh() }
                madeHere = null; adjustId = null
            }
            "cutout" -> view.setCut(null)
            "mask" -> leaveMask()
            "blur" -> { blurPreview = null; view.taps.clear() }
            "remove" -> { view.clearMask(); view.copying = false; view.copyFrom = null; view.copyShift = null }
            "move" -> { view.moveScale = 1f; view.moveDx = 0f; view.moveDy = 0f; view.moveRot = 0f; view.moveGround = null }
            "crop" -> { folded?.let { show(it) }; view.cropAngle = 0f; view.cropRatio = null; view.image?.let { view.cropRect = RectF(0f, 0f, it.width.toFloat(), it.height.toFloat()) } }
            "layers" -> { view.layerBrush = 0; several = false; view.picked.clear() }
            "export" -> { outRun++; pressed = null }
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
        panelStart("Looks", null, headBtn("More") { looksMenu() })
        val fams = listOf("All") + Recipes.mine(this).map { it.family }.distinct() + Looks.families
        if (family !in fams) family = "All"
        pickStrip(fams.map { it to it }, family) { family = it; showLooksPanel() }
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tiles = ArrayList<Pair<Tile, Look?>>()
        fun tile(key: String, name: String, look: Look?, chosen: Boolean) {
            val t = Tile(this, key, name, dp(84), dp(100)).apply { this.chosen = chosen; picture = lookThumbs[key]
                layoutParams = LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
                setOnClickListener { applyLook(look) }
                if (look != null && look.id.startsWith("my-")) setOnLongClickListener { lookMenu(look); true } }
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
            slide("Strength", 0, 100, (now.opacity * 100f / max(1, now.full)).toInt().coerceIn(0, 100), 100, onStart = { pushHistory("Look strength") }, onDone = { touched(); view.refresh() }) { v -> lookSet().forEach { l -> l.opacity = l.full * v / 100 }; view.refresh(true) }
            row(btn("Edit recipe") { adjustId = now.id; val k = now.id; selectTool("adjust"); adjustId = k; showAdjustPanel() },
                btn("Mask it") { openMask(now) }, btn("Save as mine") { saveLook() })
        }
        fillThumbs(tiles)
    }
    private var lookScroll = 0

    /** Each tile shows this photo with that look: made on the worker, small, a few at a time. */
    private fun fillThumbs(tiles: List<Pair<Tile, Look?>>) {
        val s = view.scene() ?: return
        val run = ++lookRun
        val skip = lookSet().map { it.id }
        quietly {
            val b = Compositor.thumb(Scene(s.base, s.layers.filter { it.id !in skip }), 260)
            if (lookBase?.sameAs(b) != true) { lookBase = b; synchronized(lookThumbs) { lookThumbs.clear() } }
            for ((t, l) in tiles) {
                if (run != lookRun || isFinishing) return@quietly
                val done = synchronized(lookThumbs) { lookThumbs[t.key] } ?: (if (l == null) b else if (l.kit != null) Compositor.full(Scene(b, Kits.lay(this, org.json.JSONArray(l.kit), b, null, find = false).layers)) else Develops.whole(b, l.grade)).also { synchronized(lookThumbs) { lookThumbs[t.key] = it } }
                runOnUiThread { t.picture = done }
            }
        }
    }

    /** The layers of the look in use: one, or all that came with a saved edit. */
    private fun lookSet(): List<PLayer> { val l = lookLayer ?: return emptyList(); return if (l.lookId!!.startsWith("my-")) view.pLayers.filter { it.kind == Kind.ADJUST && it.lookId == l.lookId } else listOf(l) }

    /** A saved edit goes on as the layers it was made of. */
    private fun applyKit(kit: org.json.JSONArray, id: String?, label: String, place: (List<PLayer>, List<PLayer>) -> List<PLayer>) {
        val b = view.image!!; val finds = Kits.looks(kit)
        fun put(r: Kits.Laid) { val next = place(view.pLayers.toList(), r.layers); if (next.size > MAX_LAYERS) { toast("That would be more than $MAX_LAYERS layers"); return }
            pushHistory(label); view.pLayers.clear(); view.pLayers.addAll(next); view.selectedPLayer = -1; touched(); view.refresh(); showPanel(); if (r.left.isNotEmpty()) toast("Left behind. ${r.left.joinToString(". ")}") }
        if (finds) runWork("Finding the same parts here") { val r = Kits.lay(this, kit, b, id); runOnUiThread { put(r) } } else put(Kits.lay(this, kit, b, id))
    }

    /** What to take along: only groups that are in use are offered, all of them ticked. */
    private fun askWhat(title: String, action: String, name: String?, onDone: (String, String, org.json.JSONArray) -> Unit) {
        val ls = Kits.portable(view.pLayers); if (ls.isEmpty()) { toast("There is no adjustment on this photo yet"); return }
        val used = ls.filter { it.mask == null }.flatMap { it.grade!!.used() }.toSet(); val masks = ls.count { it.mask != null }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(22, 6, 22, 0) }
        fun field(hint: String, start: String) = android.widget.EditText(this).apply { setText(start); this.hint = hint; contentDescription = hint; isSingleLine = true; setTextColor(Pal.text); setHintTextColor(Pal.textSecondary); box.addView(this) }
        val n = name?.let { field("Name", it) }; val g = name?.let { field("Group", if (family in listOf("All") + Looks.families) "Mine" else family) }
        fun tick(t: String) = android.widget.CheckBox(this).apply { text = t; isChecked = true; setTextColor(Pal.text); buttonTintList = android.content.res.ColorStateList.valueOf(Pal.accent); minHeight = dp(44); box.addView(this) }
        val ticks = Share.values().filter { it in used }.map { it to tick(it.label) }; val mt = if (masks > 0) tick(if (masks == 1) "1 mask" else "$masks masks") else null
        AlertDialog.Builder(this).setTitle(title).setView(android.widget.ScrollView(this).apply { addView(box) }).setNegativeButton("Cancel", null).setPositiveButton(action) { _, _ ->
            val k = Kits.of(view.pLayers, ticks.filter { it.second.isChecked }.map { it.first }.toSet(), mt?.isChecked == true)
            if (k.length() == 0) toast("Nothing was chosen") else onDone(n?.text?.toString()?.trim()?.ifEmpty { null } ?: "My look", g?.text?.toString()?.trim()?.ifEmpty { null } ?: "Mine", k) }.show()
    }

    private fun asLook(name: String, group: String, k: org.json.JSONArray): Look { val o = k.getJSONObject(0)
        // One plain layer is an ordinary look: its recipe opens in the sliders and works in a collage too.
        val one = k.length() == 1 && !o.has("pieces") && o.getInt("op") == 255 && Mode.of(o.optString("mode")) == Mode.NORMAL
        return Look("", name, group, if (one) Recipes.fromJson(this, o.getJSONObject("grade")) else Grade(), if (one) null else k.toString()) }

    private fun saveLook() = askWhat("Save this edit as a look", "Save", lookLayer?.name?.let { "$it, mine" } ?: "My look") { n, g, k -> Recipes.keep(this, listOf(asLook(n, g, k))); family = g.takeIf { it !in Looks.families } ?: "All"; lookScroll = 0; showPanel(); toast("$n is in $g") }

    /** Another photo's light and color, as settings on this one. */
    fun matchTo(uri: Uri) = runWork("Reading the other photo") {
        val o = Photos.decode(this, uri, 700); if (o == null) runOnUiThread { toast("Could not open that photo") } else {
            val s = view.scene()!!; val skip = lookSet().map { it.id }; val me = Compositor.thumb(Scene(s.base, s.layers.filter { it.id !in skip }), 700)
            fun px(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
            val g = com.oscarvelz.candor.engine.Match.of(px(me), px(o))
            runOnUiThread { pushHistory("Match another photo"); val set = lookSet(); view.pLayers.removeAll(set)
                addLayer(newAdjust("Matched photo", g).apply { lookId = "match"; opacity = 191 }, select = false); touched(); view.refresh(); showPanel() } } }

    private fun looksMenu() { val copied = Kits.copied(this); val mine = Recipes.mine(this)
        val all = listOf("Save this edit as a look" to ::saveLook, "Copy these settings" to { askWhat("Copy settings", "Copy", null) { _, _, k -> Kits.copy(this, k); toast("Copied. Open another photo and paste, or use them in Several photos") } }) +
            (if (copied != null) listOf("Paste settings" to { applyKit(copied, null, "Paste settings") { now, laid -> Kits.over(now, laid) } }) else emptyList()) +
            listOf("Match another photo" to { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*"; addCategory(Intent.CATEGORY_OPENABLE) }, PICK_MATCH) }) + listOf("Import looks or a table" to { pickCube() }) + (if (mine.isNotEmpty()) listOf("Save my looks to a file" to { shareLooks(mine) }) else emptyList())
        choose("Looks and settings", all.map { it.first }) { all[it].second() } }

    private fun lookMenu(l: Look) = choose(l.name, listOf("Rename", "Move to another group", "Update with the edit on screen", "Save to a file", "Remove")) { i -> when (i) {
        0 -> ask("Name this look", l.name) { n -> Recipes.change(this, l.id) { Look(l.id, n, l.family, l.grade, l.kit) }; showLooksPanel() }
        1 -> ask("Group", l.family) { g -> Recipes.change(this, l.id) { Look(l.id, l.name, g, l.grade, l.kit) }; family = g; showLooksPanel() }
        2 -> askWhat("Update ${l.name}", "Update", null) { _, _, k -> val x = asLook(l.name, l.family, k); Recipes.change(this, l.id) { Look(l.id, l.name, l.family, x.grade, x.kit) }; synchronized(lookThumbs) { lookThumbs.remove(l.id) }; showLooksPanel(); toast("${l.name} is updated. Photos made with it stay as they are") }
        3 -> shareLooks(listOf(l)); else -> askForgetLook(l) } }

    private var toFile: List<Look> = emptyList()
    private fun shareLooks(l: List<Look>) { toFile = l
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream"; putExtra(Intent.EXTRA_TITLE, (if (l.size == 1) l[0].name.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().ifEmpty { "Look" } else "My Candor looks") + ".candor") }, SAVE_LOOKS) }

    private fun applyLook(l: Look?) {
        val now = lookLayer; val set = lookSet()
        if (l?.kit != null) { if (now?.lookId == l.id) return; applyKit(org.json.JSONArray(l.kit), l.id, "Look: ${l.name}") { ls, laid -> ls.filter { it !in set } + laid }; return }
        if (l == null) { if (now == null) return; pushHistory("Look removed"); view.pLayers.removeAll(set); view.selectedPLayer = -1 }
        else if (set.size > 1 || now?.full?.let { it != 255 } == true) { pushHistory("Look: ${l.name}"); view.pLayers.removeAll(set); addLayer(newAdjust(l.name, l.grade.copy()).apply { lookId = l.id }, select = false) }
        else if (now != null) { if (now.lookId == l.id) return; pushHistory("Look: ${l.name}"); now.grade = l.grade.copy(); now.lookId = l.id; now.name = l.name }
        else { if (full()) return; pushHistory("Look: ${l.name}"); addLayer(newAdjust(l.name, l.grade.copy()).apply { lookId = l.id }, select = false) }
        touched(); view.refresh(); showLooksPanel()
    }

    private fun askForgetLook(l: Look) = AlertDialog.Builder(this).setMessage("Remove ${l.name} from your looks? Photos already made with it keep it.")
        .setPositiveButton("Remove") { _, _ -> Recipes.forget(this, l.id); showLooksPanel() }.setNegativeButton("Keep", null).show()

    private fun pickCube() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true) }, PICK_CUBE)
    }

    /** Color tables, Adobe's preset files and Candor's own, told apart by what is in them. */
    private fun importLooks(uris: List<Uri>) = runWork("Reading the looks") {
        val got = ArrayList<Look>(); val left = LinkedHashSet<String>(); var last = ""
        for (u in uris) try {
            val name = contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Look"
            val head = contentResolver.openInputStream(u)?.use { s -> val b = ByteArray(4096); val n = s.read(b); if (n > 0) String(b, 0, n) else "" } ?: ""
            fun text(): String = contentResolver.openInputStream(u)!!.use { s -> val o = java.io.ByteArrayOutputStream(); val b = ByteArray(65536); while (true) { val n = s.read(b); if (n < 0) break; require(o.size() + n < 60_000_000) { "That file is too large" }; o.write(b, 0, n) }; o.toString("UTF-8") }
            when { head.trimStart().startsWith("{") && "candor" in head -> got += Kits.import(this, text())
                "camera-raw-settings" in head || "crs:" in head || head.trimStart().startsWith("s = {") -> { val x = Kits.xmp(text(), name.substringBeforeLast('.')); require(!x.grade.isNeutral) { "$name holds no setting that Candor has" }; got += Look("", x.name, "Imported", x.grade); left += x.left }
                else -> { val c = Cubes.import(this, u, name); got += Look("", c.name, "Imported", Grade().apply { cube = c }) } }
        } catch (e: Exception) { last = if (e is IllegalArgumentException && e.message != null) e.message!! else "One of the files could not be read" }
        val l = if (got.isEmpty()) emptyList() else Recipes.keep(this, got)
        runOnUiThread { if (l.isNotEmpty()) { family = l[0].family; lookScroll = 0; if (l.size == 1) applyLook(l[0]); showLooksPanel() }
            toast(when { l.isEmpty() -> last; left.isNotEmpty() -> "Close to the original, not the same. Left out: ${left.joinToString(", ")}"; last.isNotEmpty() -> "${l.size} looks came in. $last"; l.size > 1 -> "${l.size} looks came in"; else -> "${l[0].name} came in" }) }
    }

    // ---------- adjust ----------

    private var adjustId: Long? = null        // the layer whose recipe is open, or null for the whole picture
    private var madeHere: Long? = null
    private var adjustTab = "Light"
    private val adjustTabs = listOf("Light", "Color", "Curves", "Mixer", "Grading", "Detail", "Effects")
    private var curveCh = 0
    private var band = Band.ORANGE

    private fun newAdjust(name: String, g: Grade): PLayer {
        val b = view.image!!
        return PLayer(System.nanoTime(), name, Drafts.BLANK, Drafts.BLANK, null, b.width / 2f, b.height / 2f, 1f, 0f, kind = Kind.ADJUST, grade = g, lw = b.width, lh = b.height)
    }

    /** The layer the sliders act on. Whole-picture work goes to the plain Adjust layer nearest the top. */
    private fun adjustLayer(): PLayer? = adjustId?.let { k -> view.pLayers.firstOrNull { it.id == k } }
        ?: view.pLayers.lastOrNull { it.kind == Kind.ADJUST && it.lookId == null && it.mask == null && !it.clip && !it.locked }

    /** For a change that is about to happen: remember, and make the layer if there is none yet. */
    private fun adjustStart(label: String = "Adjust"): Grade {
        pushHistory(label)
        val l = adjustLayer() ?: newAdjust("Adjust", Grade()).also { addLayer(it, select = false); madeHere = it.id; adjustId = it.id }
        // A look that is changed by hand is no longer that look.
        return l.grade ?: Grade().also { l.grade = it }
    }

    private fun adjustDone() { touched(); view.refresh() }

    private fun showAdjustPanel() {
        val l = adjustLayer(); val g = l?.grade ?: Grade()
        panelStart("Adjust", null, headBtn("Auto") { autoAdjust() }, headBtn("Reset") {
            val x = adjustLayer(); if (x?.grade?.isNeutral == false) { pushHistory("Reset adjust"); x.grade = Grade(); adjustDone(); showAdjustPanel() } })
        val photos = view.pLayers.filter { it.kind == Kind.PHOTO }
        val masked = view.pLayers.filter { it.kind == Kind.ADJUST && (it.mask != null || it.lookId != null) }
        if (photos.isNotEmpty() || masked.isNotEmpty()) {
            val base = view.pLayers.lastOrNull { it.kind == Kind.ADJUST && it.lookId == null && it.mask == null && !it.clip && !it.locked }?.id
            pickStrip(listOf<Pair<Long?, String>>(base to "Whole picture") + (photos + masked).map { it.id to it.name }, l?.id ?: base) { adjustId = it; showAdjustPanel() }
        }
        val rawTab = l?.id == null || l.id == view.pLayers.lastOrNull { it.kind == Kind.ADJUST && it.lookId == null && it.mask == null && !it.clip && !it.locked }?.id
        val isRaw = ground.dev != null && rawTab; if (adjustTab == "RAW" && !isRaw) adjustTab = "Light"
        if (isRaw && rawFirst) { adjustTab = "RAW"; rawFirst = false }
        pickStrip((if (isRaw) listOf("RAW") else emptyList()).map { it to it + if (rawChanged()) " •" else "" } + adjustTabs.map { it to it + if (tabUsed(it, g)) " •" else "" }, adjustTab) { adjustTab = it; showAdjustPanel() }
        if (adjustTab == "RAW") rawBody() else adjustBody(l, g)
    }

    private var rawFirst = true
    private var rawBusy = false; private var rawNext: RawDev? = null
    private fun rawChanged(): Boolean { val d = ground.dev ?: return false; return d.ev != 0f || !d.asShot || d.recover != 100 }

    /** Light and color as the sensor saw them: white balance and exposure before anything else is decided. */
    private fun rawBody() {
        val d = ground.dev!!; val r = try { shelf.rawFile()!! } catch (e: Exception) { return }; panelRoom()
        section("RAW · ${r.model}, ISO ${r.iso}")
        var now = d
        fun s(name: String, lo: Int, hi: Int, v: Int, rest: Int, colors: IntArray? = null, fmt: ((Int) -> String)? = null, set: (Int) -> RawDev) =
            if (fmt != null) slide(name, lo, hi, v, rest, colors, fmt, onDone = { rawDevelop(now) }) { now = set(it); rawLook(now) } else slide(name, lo, hi, v, rest, colors, onDone = { rawDevelop(now) }) { now = set(it); rawLook(now) }
        pickStrip(listOf(0 to "As shot", 5500 to "Daylight", 6500 to "Cloudy", 7500 to "Shade", 2850 to "Tungsten", 4000 to "Fluorescent"), if (d.asShot) 0 else if (d.tint == 0 || d.kelvin == 4000) d.kelvin else -1) { k -> rawDevelop(d.copy(kelvin = k, tint = if (k == 4000) 20 else 0)) }
        val warm = intArrayOf(Tracks.lch(0.68f, 0.12f, 250f), Pal.trackOff, Tracks.lch(0.78f, 0.13f, 75f))
        // Kelvin by equal steps to the eye: a hundredth of a stop each.
        fun step(k: Int) = (100 * Math.log(k / 2000.0) / Math.log(2.0)).toInt()
        fun kelvin(s: Int) = (2000 * Math.pow(2.0, s / 100.0) / 50).toInt() * 50
        val k0 = if (d.asShot) r.kelvin else d.kelvin; val t0 = if (d.asShot) r.tint else d.tint
        s("Warmth", 0, 280, step(k0), step(r.kelvin), warm, { "${kelvin(it)} K" }) { d.copy(kelvin = kelvin(it), tint = now.let { n -> if (n.asShot) t0 else n.tint }) }
        s("Tint", -150, 150, t0, r.tint, intArrayOf(Tracks.lch(0.72f, 0.13f, 150f), Pal.trackOff, Tracks.lch(0.68f, 0.15f, 330f))) { d.copy(kelvin = if (now.asShot) k0 else now.kelvin, tint = it) }
        s("Exposure", -40, 40, Math.round(d.ev * 10), 0, null, { "%+.1f".format(java.util.Locale.US, it / 10f) }) { d.copy(ev = it / 10f) }
        s("Bring back highlights", 0, 100, d.recover, 100) { d.copy(recover = it) }
        s("Color noise", 0, 100, d.calm, 0) { d.copy(calm = it) }
        note("Set these first. After Remove, Cutout or Enhance the RAW stays as it was developed; History takes you back.")
    }

    /** While the finger moves: the small picture, as many times as the phone can. */
    private fun rawLook(d: RawDev) { rawNext = d; if (rawBusy) return; rawBusy = true; val sh = shelf; val c = ground.crop
        quietly { try { while (true) { val n = rawNext ?: break; rawNext = null; val q = sh.rawFile()!!.quick(n); val p = framed(q, c); runOnUiThread { if (rawBusy) view.standIn = p } } } catch (e: Exception) { }; rawBusy = false } }

    /** The small picture through the same frame as the large one. */
    private fun framed(q: Bitmap, c: Crop): Bitmap { if (c.isWhole) return q; val k = min(1f, 1400f / max(c.w, c.h)); val o = Bitmap.createBitmap(max(1, (c.w * k).toInt()), max(1, (c.h * k).toInt()), Bitmap.Config.RGBA_F16)
        val m = c.matrix(); m.preScale(c.pw / q.width.toFloat(), c.ph / q.height.toFloat()); m.postScale(k, k); Canvas(o).drawBitmap(q, m, Paint(Paint.FILTER_BITMAP_FLAG)); o.setHasAlpha(c.angle != 0f); return o }

    private fun rawDevelop(d: RawDev) {
        rawNext = null; if (d == ground.dev) { view.standIn = null; return }
        val was = ground.dev!!; pushHistory("RAW: " + when { d.kelvin != was.kelvin || d.tint != was.tint -> "white balance"; d.ev != was.ev -> "exposure"; d.recover != was.recover -> "highlights"; else -> "color noise" }); val g = ground
        runWork("Developing", onFail = { history.drop(); refreshHistoryButtons(); view.standIn = null }) { val n = Ground(shelf.develop(d), g.crop, g.link, d); val b = Frames.render(n.raw, n.crop)
            runOnUiThread { ground = n; view.image = b; view.standIn = null; touched(); showPanel() } }
    }

    /** The sliders of the open tab, for whatever [adjustLayer] is. */
    private fun adjustBody(l: PLayer?, g: Grade) {
        panelRoom(if (adjustTab == "Curves") 1.7f else 1f)
        section(if (l != null && l.kind == Kind.PHOTO) "$adjustTab · ${l.name}" else adjustTab)
        val g0 = g.copy(); val opens = setOf(P.SHARPEN, P.VIGNETTE, P.GRAIN)
        fun s(p: P, colors: IntArray? = null) = slide(p.label, p.min, p.max, g[p].toInt(), p.def.toInt(), colors, onStart = { adjustStart(p.label) }, onDone = { adjustDone(); if (p in opens && (adjustLayer()?.grade?.get(p) ?: 0f) == 0f != (g0[p] == 0f)) showPanel() }) { v -> adjustLayer()?.grade?.set(p, v.toFloat()); view.refresh(true) }
        when (adjustTab) {
            "Light" -> listOf(P.EXPOSURE, P.CONTRAST, P.HIGHLIGHTS, P.SHADOWS, P.WHITES, P.BLACKS).forEach { s(it) }
            "Color" -> {
                row(btn("Pick a gray") { pickColor("Tap something that should be gray") { r, gg, b -> val lr = ln(Col.toLin(max(r, 0.02f)).toDouble()) / ln(2.0); val lg = ln(Col.toLin(max(gg, 0.02f)).toDouble()) / ln(2.0); val lb = ln(Col.toLin(max(b, 0.02f)).toDouble()) / ln(2.0)
                    val te = (lb - lr) / 1.04; val ti = (lg - lr - 0.42 * te) / 0.44; val k = adjustStart("Pick a gray"); k[P.TEMP] = (te * 100).toFloat().coerceIn(-100f, 100f); k[P.TINT] = (ti * 100).toFloat().coerceIn(-100f, 100f); adjustDone(); showPanel() } },
                    btn(if (g[P.MONO] > 0f) "Back to color" else "Black and white") { val k = adjustStart("Black and white"); k[P.MONO] = if (k[P.MONO] > 0f) 0f else 100f; adjustDone(); showPanel() })
                s(P.TEMP, intArrayOf(Tracks.lch(0.68f, 0.12f, 250f), Pal.trackOff, Tracks.lch(0.78f, 0.13f, 75f)))
                s(P.TINT, intArrayOf(Tracks.lch(0.72f, 0.13f, 150f), Pal.trackOff, Tracks.lch(0.68f, 0.15f, 330f)))
                s(P.VIBRANCE); s(P.SATURATION)
            }
            "Curves" -> curves(g)
            "Mixer" -> mixer(g)
            "Grading" -> {
                val hues = Tracks.hues()
                fun dot(vararg p: P) = if (p.any { g[it] != 0f }) " •" else ""
                pickRow(listOf(0 to "Shadows" + dot(P.SH_SAT, P.SH_LUM), 1 to "Mids" + dot(P.MID_SAT, P.MID_LUM), 2 to "Lights" + dot(P.HI_SAT, P.HI_LUM), 3 to "All" + dot(P.ALL_SAT, P.ALL_LUM)), toneOf) { toneOf = it; showPanel() }
                val t = listOf(Triple(P.SH_HUE, P.SH_SAT, P.SH_LUM), Triple(P.MID_HUE, P.MID_SAT, P.MID_LUM), Triple(P.HI_HUE, P.HI_SAT, P.HI_LUM), Triple(P.ALL_HUE, P.ALL_SAT, P.ALL_LUM))[toneOf]
                s(t.first, hues); s(t.second); s(t.third); if (toneOf < 3) { s(P.BLENDING); s(P.BALANCE) }
            }
            "Detail" -> { listOf(P.TEXTURE, P.CLARITY, P.DEHAZE, P.SHARPEN).forEach { s(it) }; if (g[P.SHARPEN] > 0f) { s(P.SHARP_RADIUS); s(P.SHARP_EDGES) }; s(P.DENOISE); note("Double tap the photo to zoom in; sharpness and noise only show their real size close up.") }
            // The finer sliders come only once the first one is in use.
            "Effects" -> { s(P.VIGNETTE); if (g[P.VIGNETTE] != 0f) { s(P.VIG_MID); s(P.VIG_SOFT); s(P.VIG_ROUND) }; s(P.GRAIN); if (g[P.GRAIN] > 0f) { s(P.GRAIN_SIZE); s(P.GRAIN_ROUGH) }; listOf(P.FADE, P.GLOW, P.HALATION).forEach { s(it) } }
        }
    }

    private fun tabUsed(t: String, g: Grade): Boolean = when (t) {
        "Light" -> listOf(P.EXPOSURE, P.CONTRAST, P.HIGHLIGHTS, P.SHADOWS, P.WHITES, P.BLACKS).any { g[it] != 0f }
        "Color" -> listOf(P.TEMP, P.TINT, P.VIBRANCE, P.SATURATION, P.MONO).any { g[it] != 0f }
        "Curves" -> g.hasCurves; "Mixer" -> g.hasMix || g.hasSpots; "Grading" -> listOf(P.SH_SAT, P.MID_SAT, P.HI_SAT, P.ALL_SAT, P.SH_LUM, P.MID_LUM, P.HI_LUM, P.ALL_LUM).any { g[it] != 0f }
        "Detail" -> listOf(P.TEXTURE, P.CLARITY, P.DEHAZE, P.SHARPEN, P.DENOISE).any { g[it] != 0f }
        else -> listOf(P.VIGNETTE, P.GRAIN, P.FADE, P.GLOW, P.HALATION).any { g[it] != 0f }
    }

    private var toneOf = 0
    private var spotAt = -1

    /** The next tap on the photo answers with the color there, as the open recipe receives it. */
    private fun pickColor(say: String, onPick: (Float, Float, Float) -> Unit) { toast(say)
        view.pickOnce = { p -> val me = adjustLayer(); val i = if (me == null) view.pLayers.size else view.pLayers.indexOf(me); val b = view.image!!
            if (me?.kind == Kind.PHOTO) { val c = photoColor(p); onPick(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f) } else {
            val s = Compositor.thumb(Scene(b, view.pLayers.take(i).map { it.snap() }), 1200); val k = s.width / b.width.toFloat(); var r = 0; var g = 0; var bl = 0; var n = 0
            for (y in -2..2) for (x in -2..2) { val c = s.getPixel((p.x * k + x).toInt().coerceIn(0, s.width - 1), (p.y * k + y).toInt().coerceIn(0, s.height - 1)); r += Color.red(c); g += Color.green(c); bl += Color.blue(c); n += 255 }
            onPick(r / n.toFloat(), g / n.toFloat(), bl / n.toFloat()) } } }

    private fun curves(g: Grade) {
        pickRow(listOf(0 to "All", 1 to "Red", 2 to "Green", 3 to "Blue"), curveCh) { curveCh = it; showPanel() }
        val ink = intArrayOf(Pal.accentBright, Color.parseColor("#E5746A"), Color.parseColor("#8CC58A"), Color.parseColor("#7FA9E0"))[curveCh]
        val hist = view.image?.let { b -> val t = Mips.fit(b, 200); val h = IntArray(64); val p = IntArray(t.width * t.height); t.getPixels(p, 0, t.width, 0, 0, t.width, t.height)
            for (c in p) h[(if (curveCh == 0) (Planes.luma(c) * 255).toInt() else (c ushr (24 - 8 * curveCh)) and 255) / 4]++; h }
        val cv = CurveView(this, g.curves[curveCh].toMutableList(), ink, hist)
        cv.onStart = { adjustStart("Curves") }; cv.onLive = { pts -> adjustLayer()?.grade?.curves?.set(curveCh, pts); view.refresh(true) }; cv.onDone = { adjustDone() }
        put(cv, 8)
        note("Tap the line to add a point, drag it, double tap a point to remove it.")
        if (g.curves[curveCh] != Grade.IDENTITY) row(btn("Straighten this curve") { adjustStart().curves[curveCh] = Grade.IDENTITY; adjustDone(); showPanel() })
    }

    private fun mixer(g: Grade) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (g.spots.size < 8) r.addView(TextView(this).apply { text = "Pick"; textSize = 13f; setTextColor(Pal.accentBright); gravity = Gravity.CENTER; padAll(12, 8, 12, 8); contentDescription = "Pick a color from the photo"; background = pressBg(Pal.sunken, Pal.border, 14)
            setOnClickListener { pickColor("Tap the color to change") { r0, g0, b0 -> val now = adjustLayer()?.grade ?: Grade(); val e = now.only(setOf(Share.LIGHT, Share.COLOR, Share.CURVES)).also { for (x in listOf(P.VIBRANCE, P.SATURATION, P.MONO)) it[x] = 0f }; val c = floatArrayOf(r0, g0, b0); Lut.Eval(e).run(c, FloatArray(3)); val o = FloatArray(3); Guide.lab(c[0], c[1], c[2], o)
                val n = Grade.Spot(o[0], hypot(o[1], o[2]), ((Math.toDegrees(atan2(o[2], o[1]).toDouble()) + 360) % 360).toFloat()); val t = adjustStart("Pick a color"); t.spots = t.spots + n; spotAt = t.spots.lastIndex; adjustDone(); showPanel() } } })
        for (b in Band.values()) r.addView(swatch(Tracks.lch(0.70f, 0.14f, b.hue), spotAt < 0 && b == band) { band = b; spotAt = -1; showPanel() }.apply { contentDescription = b.label })
        if (spotAt >= g.spots.size) spotAt = -1
        g.spots.forEachIndexed { i, p -> r.addView(swatch(Tracks.lch(p.l, p.c, p.h), spotAt == i) { spotAt = i; showPanel() }.apply { contentDescription = "Picked color ${i + 1}" }) }
        put(strip(r), 8)
        if (spotAt >= 0) { val p = g.spots[spotAt]; val at = spotAt
            fun q(name: String, lo: Int, v: Float, rest: Int, colors: IntArray?, set: (Grade.Spot, Float) -> Grade.Spot) = slide(name, lo, 100, v.toInt(), rest, colors, onStart = { adjustStart(name) }, onDone = { adjustDone() }) { x -> adjustLayer()?.grade?.let { k -> k.spots = k.spots.mapIndexed { j, o -> if (j == at) set(o, x.toFloat()) else o } }; view.refresh(true) }
            val c = max(0.1f, p.c)
            q("Picked hue", -100, p.hue, 0, intArrayOf(Tracks.lch(p.l, c, p.h - 45), Tracks.lch(p.l, c, p.h), Tracks.lch(p.l, c, p.h + 45))) { o, x -> o.copy(hue = x) }
            q("Picked strength", -100, p.sat, 0, intArrayOf(Tracks.lch(p.l, 0f, p.h), Tracks.lch(p.l, c, p.h), Tracks.lch(p.l, c * 2, p.h))) { o, x -> o.copy(sat = x) }
            q("Picked lightness", -100, p.lum, 0, intArrayOf(Tracks.lch(p.l * 0.5f, c, p.h), Tracks.lch(p.l, c, p.h), Tracks.lch(min(1f, p.l * 1.35f), c, p.h))) { o, x -> o.copy(lum = x) }
            q("Reach", 0, p.reach, 40, null) { o, x -> o.copy(reach = x) }
            row(btn("Forget this color") { val k = adjustStart("Forget a color"); k.spots = k.spots.filterIndexed { j, _ -> j != at }; spotAt = -1; adjustDone(); showPanel() }); return }
        val i = band.ordinal * 3
        val tracks = listOf(intArrayOf(Tracks.lch(0.7f, 0.14f, band.hue - 32), Tracks.lch(0.7f, 0.14f, band.hue), Tracks.lch(0.7f, 0.14f, band.hue + 32)),
            intArrayOf(Tracks.lch(0.7f, 0f, band.hue), Tracks.lch(0.7f, 0.08f, band.hue), Tracks.lch(0.7f, 0.17f, band.hue)),
            intArrayOf(Tracks.lch(0.35f, 0.08f, band.hue), Tracks.lch(0.65f, 0.12f, band.hue), Tracks.lch(0.9f, 0.06f, band.hue)))
        listOf("Hue", "Strength", "Lightness").forEachIndexed { k, n ->
            slide("${band.label} ${n.lowercase()}", -100, 100, g.mix[i + k].toInt(), 0, tracks[k], onStart = { adjustStart("${band.label} ${n.lowercase()}") }, onDone = { adjustDone() }) { v -> adjustLayer()?.grade?.let { it.mix[i + k] = v.toFloat() }; view.refresh(true) }
        }
    }

    private fun autoAdjust() {
        val l = adjustLayer(); val s = view.scene() ?: return
        runWork("Reading the light") {
            val b = if (l?.kind == Kind.PHOTO) Mips.fit(l.bitmap, 400) else Compositor.thumb(Scene(s.base, s.layers.takeWhile { it.id != l?.id }), 400)
            val p = IntArray(b.width * b.height); b.getPixels(p, 0, b.width, 0, 0, b.width, b.height)
            val a = Auto.of(p)
            runOnUiThread {
                val g = adjustStart("Auto")
                for (x in listOf(P.EXPOSURE, P.CONTRAST, P.HIGHLIGHTS, P.SHADOWS, P.WHITES, P.BLACKS, P.VIBRANCE, P.CLARITY)) g[x] = a[x]
                adjustDone(); adjustTab = "Light"; showPanel()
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
        if (requestCode == PICK_MATCH) { data.data?.let { matchTo(it) }; return }
        if (requestCode == SAVE_LOOKS) { val l = toFile; data.data?.let { u -> runWork("Saving the looks") { val t = Kits.export(this, l).toByteArray(); contentResolver.openOutputStream(u, "w")!!.use { it.write(t) }; runOnUiThread { toast(if (l.size == 1) "${l[0].name} is saved. Open the file with Import on any phone with Candor" else "${l.size} looks are saved in one file") } } }; return }
        if (requestCode == PICK_CUBE) { val u = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data); if (u.isNotEmpty()) importLooks(u); return }
        if (requestCode != PICK_LAYER) return
        val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } } ?: listOfNotNull(data.data)
        val room = MAX_PHOTOS - view.pLayers.count { it.kind == Kind.PHOTO }
        runWork(if (uris.size > 1) "Adding layers" else "Adding layer") {
            val bs = uris.take(room).mapNotNull { Photos.decode(this, it, 4096) }
            runOnUiThread { if (bs.isEmpty()) toast("Could not open that photo") else addPhotos(bs); if (uris.size > room) toast("$MAX_PHOTOS photo layers is the limit; the rest were left out") }
        }
    }

    fun addPhotos(bs: List<Bitmap>) {
        val base = view.image ?: return
        pushHistory(if (bs.size > 1) "Add ${bs.size} photos" else "Add a photo")
        for ((i, b) in bs.withIndex()) {
            val scale = 0.7f * min(base.width / b.width.toFloat(), base.height / b.height.toFloat())
            val step = min(base.width, base.height) * 0.05f * i
            addLayer(PLayer(System.nanoTime(), "Photo ${view.pLayers.count { it.kind == Kind.PHOTO } + 1}", b, b, null, base.width / 2f + step, base.height / 2f + step, scale, 0f))
        }
        touched(); if (tool != "layers") selectTool("layers") else { view.refresh(); showLayersPanel() }
    }

    private fun tabs(l: PLayer) = when (l.kind) {
        Kind.PHOTO -> listOf("blend" to "Blend", "mask" to "Erase", "style" to "Style", "place" to "Place")
        Kind.FILL -> listOf("color" to "Color", "blend" to "Blend", "mask" to "Mask", "place" to "Order")
        Kind.ADJUST -> listOf("blend" to "Blend", "mask" to "Mask", "place" to "Order")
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
        fun change(b: () -> Unit) { pushHistory("${l.name}: ${tabs(l).firstOrNull { it.first == layerTab }?.second?.lowercase() ?: "layer"}"); b(); touched(); view.refresh(); showLayersPanel() }
        val tabs = tabs(l)
        if (tabs.none { it.first == layerTab }) layerTab = tabs[0].first
        if (layerTab != "mask") view.layerBrush = 0
        pickRow(tabs, layerTab) { layerTab = it; showLayersPanel(); view.refresh() }
        when (layerTab) {
            "color" -> fillTab(l, ::change)
            "blend" -> {
                section("Blend")
                pickStrip(Mode.values().map { it to it.label }, l.mode) { m -> change { l.mode = m } }
                slide("Opacity", 0, 100, Math.round(l.opacity / 2.55f), 100, onStart = { pushHistory("${l.name}: opacity") }, onDone = { touched(); view.refresh() }) { l.opacity = Math.round(it * 2.55f); view.refresh(true) }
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
            pickRow(listOf(false to "Paint freely", true to "Stop at edges"), view.brushEdges) { view.brushEdges = it; showPanel() }
        }
        if (view.penSeen) pickRow(listOf(false to "Fingers move the photo", true to "Fingers paint too"), view.fingerPaints) { view.fingerPaints = it; showPanel() }
    }

    private fun maskTab(l: PLayer, change: (() -> Unit) -> Unit) {
        if (l.kind != Kind.PHOTO) {
            row(btn(if (l.mask == null) "Choose where it counts" else "Edit its mask", true) { openMask(l) }, *(if (l.mask != null) arrayOf<View>(btn("Everywhere") { change { l.mask = null } }) else emptyArray()))
            return
        }
        section("Brush")
        val opts = listOf(0 to "Move", 1 to "Hide", 2 to "Show")
        pickRow(opts, view.layerBrush) { view.layerBrush = it; showLayersPanel(); view.invalidate() }
        if (view.layerBrush != 0) brushSliders(true)
        section("Whole mask")
        row(btn("Show all") { change { l.alphaMask = null; l.maskTouched() } },
            btn("Hide all") { change { l.alphaMask = l.newMask(false); l.maskTouched(); view.layerBrush = 2 } },
            btn("Invert") { change { Layers.invert(l) } })
        val src = l.bitmap
        val ai = Pack.has(this, Pack.ISNET)
        fun cut(label: String, make: () -> Bitmap) { pushHistory(); runWork(label, onFail = { history.drop(); refreshHistoryButtons() }) { val m = make()
            runOnUiThread { Layers.composeCut(l, m)
                touched(); view.refresh(); showLayersPanel() } } }
        if (ai) row(btn("Subject", true) { cut("Finding the subject") { Ai.cutoutGeneral(this, src) } }, btn("Person") { if (Pack.has(this, Pack.MODNET)) cut("Finding the person") { Ai.cutoutPeople(this, src) } else needPack() })
        row(btn("Plain backdrop") { cut("Finding the backdrop") { Imaging.autoCutMask(src, 26) } },
            btn("Lights") { cut("Reading the light") { Layers.lightMask(src, true) } }, btn("Darks") { cut("Reading the light") { Layers.lightMask(src, false) } })
        if (!ai) note("Subject and Person arrive with the AI pack, on the home screen.")
        slide("Feather edge", 0, 30, l.feather, 0, onStart = { pushHistory() }, onDone = { touched(); view.refresh() }) { l.feather = it; view.refresh(true) }
    }

    private fun needPack() = toast("That needs the AI pack, on the home screen")

    private fun placeTab(l: PLayer, change: (() -> Unit) -> Unit) {
        val i = view.selectedPLayer; val b = view.image!!
        if (l.kind == Kind.PHOTO) {
            val set = view.together(l).ifEmpty { listOf(l) }; val f = l.frame()
            fun put(dx: Float, dy: Float, k: Float = 1f, turn: Float = 0f) = change { view.carry(set, dx, dy, k, turn, l.cx, l.cy) }
            fun n(v: Float) = if (abs(v - Math.round(v)) < 0.05f) "${Math.round(v)}" else String.format(java.util.Locale.US, "%.1f", v)
            fun num(name: String, v: Float, unit: String = "", set: (Float) -> Unit) = btn("$name ${n(v)}$unit") { ask("$name$unit", n(v)) { t -> t.replace(',', '.').toFloatOrNull()?.let(set) ?: toast("Type a number") } }.apply { textSize = 12.5f; padAll(3, 11, 3, 11) }
            section(if (set.size > 1) "Exact place, ${set.size} layers together" else "Exact place")
            row(num("Left", f.l) { put(it - f.l, 0f) }, num("Top", f.t) { put(0f, it - f.t) }, num("Width", l.lw * l.scale) { if (it >= 2) put(0f, 0f, it / (l.lw * l.scale)) else toast("Two pixels is the least") }, num("Turn", tidyAngle(l.rotation), "°") { put(0f, 0f, 1f, it - l.rotation) })
            // One pixel, or a tenth of a degree, at a time; held down, faster and faster.
            iconRow(listOf(R.drawable.ic_go_left to "Left one pixel", R.drawable.ic_go_up to "Up one pixel", R.drawable.ic_go_down to "Down one pixel", R.drawable.ic_go_right to "Right one pixel", R.drawable.ic_turn_left to "Turn left a little", R.drawable.ic_turn_right to "Turn right a little"), true) { i, step ->
                when (i) { 0 -> view.carry(set, -step, 0f); 1 -> view.carry(set, 0f, -step); 2 -> view.carry(set, 0f, step); 3 -> view.carry(set, step, 0f); 4 -> view.carry(set, 0f, 0f, 1f, -step / 10, l.cx, l.cy); else -> view.carry(set, 0f, 0f, 1f, step / 10, l.cx, l.cy) } }
            section(if (set.size > 1) "Align to each other" else "Align to the photo")
            val sides = Placing.Side.values(); val icons = listOf(R.drawable.ic_al_left, R.drawable.ic_al_middle, R.drawable.ic_al_right, R.drawable.ic_al_top, R.drawable.ic_al_center, R.drawable.ic_al_bottom); val says = listOf("Left edges", "Middles", "Right edges", "Top edges", "Centers", "Bottom edges")
            fun moved(d: List<Pair<Float, Float>>) = change { set.forEachIndexed { k, x -> x.cx += d[k].first; x.cy += d[k].second } }
            val fs = set.map { it.frame() }; val to = if (set.size > 1) fs.reduce { x, y -> x.and(y) } else Frame4(0f, 0f, b.width.toFloat(), b.height.toFloat())
            iconRow(icons.zip(says)) { i, _ -> moved(Placing.align(fs, to, sides[i])) }
            if (set.size > 2) iconRow(listOf(R.drawable.ic_sp_across to "Even gaps across", R.drawable.ic_sp_down to "Even gaps down")) { i, _ -> moved(Placing.spread(fs, i == 0)) }
            section("Several layers")
            row(btn(if (several) "Done picking" else "Pick more") { several = !several; if (several) toast("Tap other layers in the column"); showLayersPanel() },
                *(if (l.group != 0L) arrayOf<View>(btn("Ungroup") { change { val g = l.group; view.pLayers.forEach { if (it.group == g) it.group = 0 }; view.picked.clear() } }) else if (set.size > 1) arrayOf<View>(btn("Group") { change { val g = System.nanoTime(); set.forEach { it.group = g }; view.picked.clear(); several = false } }) else emptyArray()))
            section("Size")
            row(btn("Fit") { change { l.rotation = 0f; l.scale = min(b.width / l.lw.toFloat(), b.height / l.lh.toFloat()); l.cx = b.width / 2f; l.cy = b.height / 2f } },
                btn("Fill") { change { l.rotation = 0f; l.scale = max(b.width / l.lw.toFloat(), b.height / l.lh.toFloat()); l.cx = b.width / 2f; l.cy = b.height / 2f } },
                btn("Real pixels") { change { l.scale = 1f } }, btn("Flip") { change { l.flipH = !l.flipH } })
        }
        section("Order")
        fun moveTo(t: Int) { if (t != i && t in view.pLayers.indices) change { view.pLayers.add(t, view.pLayers.removeAt(i)); view.selectedPLayer = t } }
        row(btn("To bottom") { moveTo(0) }, btn("Down") { moveTo(i - 1) }, btn("Up") { moveTo(i + 1) }, btn("To top") { moveTo(view.pLayers.lastIndex) })
        row(btn("Duplicate") { if (!full()) change { addLayer(l.twin().apply { if (kind == Kind.PHOTO) { cx += b.width * 0.03f; cy += b.width * 0.03f } }) } }, btn(if (l.locked) "Unlock" else "Lock") { change { l.locked = !l.locked } },
            btn("Delete") { change { view.pLayers.removeAt(i); view.selectedPLayer = min(i, view.pLayers.lastIndex) }; toast("${l.name} removed. Undo brings it back.") })
        row(btn("Flatten up to here") { flatten(i) })
    }

    /** Layers in the column are being picked beside the selected one. */
    private var several = false

    private fun tidyAngle(a0: Float): Float { var a = a0 % 360; if (a > 180) a -= 360; if (a <= -180) a += 360; return a }

    /** A row of small picture buttons. With [again], holding one repeats it, ten times as far after a while; one hold is one step of the history. */
    private fun iconRow(what: List<Pair<Int, String>>, again: Boolean = false, act: (Int, Float) -> Unit) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        what.forEachIndexed { i, (icon, says) ->
            val v = ImageView(this).apply { setImageDrawable(resources.getDrawable(icon, theme)); setColorFilter(Pal.text); contentDescription = says; background = pressBg(Pal.card, Pal.borderQuiet, 12); padAll(9, 9, 9, 9); isClickable = true; isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { if (i < what.lastIndex) rightMargin = dp(6) } }
            if (!again) v.setOnClickListener { act(i, 1f) } else {
                var n = 0; var began = false
                fun go(step: Float) { if (!began) { began = true; pushHistory("Nudge") }; act(i, step); view.refresh(true) }
                val tick = object : Runnable { override fun run() { n++; go(if (n > 14) 10f else 1f); v.postDelayed(this, 60) } }
                v.setOnTouchListener { _, e -> when (e.actionMasked) { MotionEvent.ACTION_DOWN -> { v.isPressed = true; n = 0; began = false; panelScroll.requestDisallowInterceptTouchEvent(true); v.postDelayed(tick, 380) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; v.removeCallbacks(tick); if (e.actionMasked == MotionEvent.ACTION_UP && n == 0) v.performClick(); if (began) { touched(); view.refresh(); v.post { showLayersPanel() } } } }; true }
                v.setOnClickListener { go(1f); touched(); view.refresh(); v.post { showLayersPanel() } }
            }
            r.addView(v)
        }
        put(r, 8)
    }

    /** Press the photo and every layer up to [upTo] into one picture. */
    private fun flatten(upTo: Int) {
        if (upTo < 0) return
        pushHistory("Flatten")
        val s = view.scene()!!
        runWork("Flattening", onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = Compositor.full(Scene(s.base, s.layers.take(upTo + 1)))
            land(out) { repeat(upTo + 1) { view.pLayers.removeAt(0) }; view.selectedPLayer = -1; view.refresh(); refreshLayerStrip(); showPanel() }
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
            val item = stripItem((if (l.clip) "↳ " else "") + l.name, view.selectedPLayer == i || l.id in view.picked, l.visible) {
                if (several && view.selectedPLayer in view.pLayers.indices && view.selectedPLayer != i) { if (!view.picked.remove(l.id)) view.picked.add(l.id) }
                else if (view.selectedPLayer != i) { view.selectedPLayer = i; view.layerBrush = 0; view.picked.clear() }; view.refresh(); showLayersPanel() }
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
                    if (e.actionMasked == MotionEvent.ACTION_UP && t != index) { pushHistory("Reorder layers"); view.pLayers.add(t, view.pLayers.removeAt(index)); view.selectedPLayer = t; touched(); view.refresh() }
                    strip.post { showLayersPanel() }
                    return@setOnTouchListener true
                }
            }
            on
        }
    }

    // ---------- masks ----------

    private var maskId: Long? = null
    private var maskArea = true
    /** Set while the next piece is being chosen. */
    private var joinNext: Join? = null
    private var tapKeep = true
    /** 0 best guess, 1 to 3 from the smallest answer to the largest. */
    private var tapReach = 0

    private fun openMask(l: PLayer) { selectTool("mask"); maskId = l.id; maskArea = true; joinNext = null; view.maskPart = 0; showMaskPanel(); view.refresh() }

    private fun leaveMask() {
        // A mask that covers nothing and does nothing leaves nothing behind.
        val none = view.pLayers.filter { l -> l.kind == Kind.ADJUST && l.grade?.isNeutral != false && l.mask?.parts?.all { isBlank(it) } == true }
        if (none.isNotEmpty()) { view.pLayers.removeAll(none); view.selectedPLayer = -1 }
        maskId = null; joinNext = null; adjustId = null; view.maskHand = 0; view.maskWash = false; view.taps.clear()
    }

    private fun isBlank(q: Part) = if (q.by.painted) q.plate?.isEmpty != false && !q.invert else q.by == By.COLOR && q.p.size < 4

    private val By.icon: Int get() = when (this) { By.SUBJECT -> R.drawable.ic_m_subject; By.SKY -> R.drawable.ic_m_sky; By.BACKGROUND -> R.drawable.ic_m_background; By.OBJECT -> R.drawable.ic_m_object
        By.BRUSH -> R.drawable.ic_m_brush; By.LINEAR -> R.drawable.ic_m_linear; By.RADIAL -> R.drawable.ic_m_radial; By.COLOR -> R.drawable.ic_m_color; By.LIGHT -> R.drawable.ic_m_light; By.DISTANCE -> R.drawable.ic_m_distance; By.LAMP -> R.drawable.ic_m_lamp }

    private fun showMaskPanel() {
        val l = view.pLayers.firstOrNull { it.id == maskId }
        if (l == null) maskId = null
        view.selectedPLayer = view.pLayers.indexOf(l)
        val set = l?.mask
        if (l == null || set == null || joinNext != null) { chooseKind(l); return }
        view.maskPart = view.maskPart.coerceIn(set.parts.indices); val q = set.parts[view.maskPart]
        adjustId = l.id
        val g = l.grade
        panelStart(l.name, null, headBtn("New") { maskId = null; view.maskWash = false; showMaskPanel(); view.refresh() }, headBtn("More") { maskMenu(l) })
        val masks = view.pLayers.filter { it.mask != null }
        if (masks.size > 1) pickStrip(masks.map { it.id to it.name }, l.id) { maskId = it; view.maskPart = 0; view.taps.clear(); showMaskPanel(); view.refresh() }
        if (g != null) pickStrip(listOf("Area" to "Area") + adjustTabs.map { it to it + if (tabUsed(it, g)) " •" else "" }, if (maskArea) "Area" else adjustTab) { maskArea = it == "Area"; if (!maskArea) adjustTab = it; showMaskPanel(); view.refresh() } else maskArea = true
        view.maskWash = maskArea && q.by != By.LAMP; view.onLampMoved = { relight() }
        if (!maskArea) { view.maskHand = 0; view.onTapPoint = null; adjustBody(l, g!!); return }
        panelRoom()
        if (set.parts.size > 1) pickStrip(set.parts.mapIndexed { i, p -> i to (if (i == 0) "" else when (p.join) { Join.ADD -> "+ "; Join.SUBTRACT -> "\u2212 "; Join.INTERSECT -> "\u2229 " }) + p.by.label }, view.maskPart) { view.maskPart = it; view.taps.clear(); view.maskHand = 0; showMaskPanel(); view.refresh() }
        pieceTools(l, q)
        section("Combine")
        row(*Join.values().map { j -> btn(j.label) { joinNext = j; showMaskPanel() } }.toTypedArray())
        slide("Strength", 0, 100, Math.round(l.opacity / 2.55f), 100, onStart = { pushHistory("${l.name}: strength") }, onDone = { touched(); view.refresh() }) { l.opacity = Math.round(it * 2.55f); view.refresh(true) }
    }

    /** One short sheet: nine ways to say which part of the photo is meant. */
    private fun chooseKind(l: PLayer?) {
        view.maskHand = 0; view.maskWash = false; view.onTapPoint = null; panelRoom()
        val masks = view.pLayers.filter { it.mask != null }; val j = joinNext
        panelStart(if (j != null) when (j) { Join.ADD -> "Add to the mask"; Join.SUBTRACT -> "Take away"; Join.INTERSECT -> "Keep only the overlap with" } else if (l != null) "Where ${l.name} counts" else "Mask", if (j == null && l == null && masks.isEmpty()) "Choose the part of the photo you want to change." else null,
            *(if (j != null) arrayOf<View>(headBtn("Back") { joinNext = null; showMaskPanel() }) else emptyArray()))
        if (j == null && l == null && masks.isNotEmpty()) pickStrip(masks.map { it.id to it.name }, -1L) { maskId = it; maskArea = true; view.maskPart = 0; showMaskPanel(); view.refresh() }
        for (three in listOf(By.SUBJECT, By.SKY, By.BACKGROUND, By.OBJECT, By.BRUSH, By.LINEAR, By.RADIAL, By.LAMP, By.COLOR, By.LIGHT, By.DISTANCE).chunked(4)) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (b in three) r.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; padAll(4, 9, 4, 8); background = pressBg(Pal.sunken, Pal.borderQuiet, 14); contentDescription = b.label
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = if (b != three.last() || three.size < 4) dp(7) else 0 }
                addView(ImageView(this@EditorActivity).apply { layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)); setImageDrawable(resources.getDrawable(b.icon, theme)); setColorFilter(Pal.accentBright) })
                addView(TextView(this@EditorActivity).apply { text = b.label; textSize = 12f; gravity = Gravity.CENTER; typeface = Type.uiMedium; setTextColor(Pal.text); layoutParams = full(4) })
                setOnClickListener { newPiece(b) } })
            repeat(4 - three.size) { r.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
            put(r, 8)
        }
    }

    private fun newPiece(by: By) {
        val src = view.image ?: return; val need = when (by) { By.SUBJECT, By.BACKGROUND -> if (Pack.has(this, Pack.ISNET) || Pack.has(this, Pack.BIREF)) null else ""; By.OBJECT -> if (Pack.has(this, Pack.SAM_ENC) && Pack.has(this, Pack.SAM_DEC)) null else ""; By.SKY, By.DISTANCE, By.LAMP -> if (Pack.has(this, Pack.DEPTH)) null else ""; else -> null }
        if (need != null) { needPack(); return }
        val join = joinNext ?: Join.ADD; val w = src.width.toFloat() / max(src.width, src.height); val h = src.height.toFloat() / max(src.width, src.height)
        when (by) {
            By.SUBJECT, By.BACKGROUND, By.SKY -> runWork(if (by == By.SKY) "Finding the sky" else "Finding the subject") {
                val m = if (by == By.SKY) Ai.sky(this, src) else Ai.cutoutGeneral(this, src)
                val p = PLayer.plateOf(if (by == By.BACKGROUND) inverted(m) else m)
                runOnUiThread { if (p.isEmpty) toast(if (by == By.SKY) "No sky was found here" else "Nothing was found here") else putPiece(Part(by, join, plate = p, p = floatArrayOf(0f))) }
            }
            By.OBJECT -> { tapKeep = true; tapReach = 0; view.taps.clear(); putPiece(Part(by, join, p = floatArrayOf(0f))) }
            By.BRUSH -> putPiece(Part(by, join, p = floatArrayOf(0f)))
            By.LINEAR -> putPiece(Part(by, join, p = floatArrayOf(w / 2, h * 0.22f, w / 2, h * 0.62f)))
            By.RADIAL -> putPiece(Part(by, join, p = floatArrayOf(w / 2, h / 2, min(w, h) * 0.32f, min(w, h) * 0.32f, 0f, 0.5f)))
            By.COLOR -> putPiece(Part(by, join, p = floatArrayOf(0.2f)))
            By.LIGHT -> putPiece(Part(by, join, p = floatArrayOf(0.62f, 1f, 0.16f)))
            By.DISTANCE -> runWork("Measuring the distances") { val d = Ai.distance(this, src); runOnUiThread { putPiece(Part(by, join, plate = d, p = floatArrayOf(0.55f, 1f, 0.2f))) } }
            By.LAMP -> runWork("Measuring the distances") { val f = Ai.relief(this, src); val p = floatArrayOf(w * 0.72f, h * 0.28f, 0.45f, 0.7f, 0.7f); val q = Part(by, join, plate = f.plate(p), p = p); runOnUiThread { relief = src to f; putPiece(q)
                // A lamp gives light: strong enough to see at once, and a little warm.
                if (join == Join.ADD) view.pLayers.firstOrNull { it.id == maskId }?.let { l -> if (l.mask?.parts?.size == 1 && l.grade?.isNeutral == true) { l.grade!![P.EXPOSURE] = 75f; l.grade!![P.TEMP] = 30f; view.maskWash = false; view.refresh(); showMaskPanel() } } } }
        }
    }

    private var relief: Pair<Bitmap, com.oscarvelz.candor.engine.Relief>? = null
    private var lampBusy = false; private var lampNext = false

    /** Work the lamp's light out again, as often as the phone can while it moves. */
    private fun relight() {
        val l = view.pLayers.firstOrNull { it.id == maskId } ?: return; if (pieceNow()?.by != By.LAMP) return; lampNext = true; if (lampBusy) return
        val b = view.image!!
        // The lamp was set before a crop: lay the mask on today's picture first, when nothing else hangs on its old place.
        if (l.lw != b.width || l.lh != b.height) { if (l.mask!!.parts.size > 1) return; val q = pieceNow()!!; val at = l.toBase(q.p[0] * max(l.lw, l.lh), q.p[1] * max(l.lw, l.lh)); val k = max(l.lw, l.lh) * l.scale / max(b.width, b.height); l.lw = b.width; l.lh = b.height; l.cx = b.width / 2f; l.cy = b.height / 2f; l.scale = 1f; l.rotation = 0f; l.flipH = false
            setPiece(q.with(p = floatArrayOf(at.x / max(b.width, b.height), at.y / max(b.width, b.height), q.p[2], q.p[3] * k, q.p[4])), true) }
        lampBusy = true
        quietly { try { val f = relief?.takeIf { it.first === b }?.second ?: Ai.relief(this, b).also { relief = b to it }
            while (lampNext) { lampNext = false; val q = pieceNow()?.takeIf { it.by == By.LAMP } ?: break; val pl = f.plate(q.p); runOnUiThread { pieceNow()?.takeIf { it.by == By.LAMP }?.let { setPiece(it.with(plate = pl), lampNext) } } } } catch (e: Exception) { runOnUiThread { toast("The light could not be worked out") } }; lampBusy = false; if (lampNext) runOnUiThread { relight() } }
    }

    private fun putPiece(q: Part) {
        val old = view.pLayers.firstOrNull { it.id == maskId }
        if (old == null && full()) return
        pushHistory((if (old?.mask != null) "Mask, ${q.join.label.lowercase()}: " else "Mask: ") + q.by.label)
        val l = old ?: newAdjust((1..99).map { if (it == 1) q.by.label else "${q.by.label} $it" }.first { n -> view.pLayers.none { it.name == n } }, Grade()).also { addLayer(it) }
        val first = l.mask == null
        // The pieces live in the space of today's picture, so a layer made before a crop is laid on it again.
        if (first) { val b = view.image!!; l.mask = MaskSet(emptyList()); if (l.lw != b.width || l.lh != b.height) { l.cx = b.width / 2f; l.cy = b.height / 2f; l.scale = b.width / l.lw.toFloat(); l.rotation = 0f; l.flipH = false } }
        l.mask = l.mask!!.with(parts = l.mask!!.parts + q)
        maskId = l.id; view.maskPart = l.mask!!.parts.lastIndex; joinNext = null; touched()
        view.maskHand = when (q.by) { By.BRUSH -> 1; By.OBJECT -> 3; else -> 0 }
        val found = first && q.by.reads && q.by != By.OBJECT && q.by != By.LAMP && q.by != By.DISTANCE && l.grade != null
        maskArea = !found; if (found) adjustTab = "Light"
        showMaskPanel(); view.refresh()
        // Show what was found for a moment, then get out of the way of the light.
        if (found) { view.maskWash = true; view.postDelayed({ if (!maskArea || tool != "mask") view.maskWash = false }, 1300) }
    }

    /** Replace the open piece. */
    private fun setPiece(q: Part, live: Boolean = false) { val l = view.pLayers.firstOrNull { it.id == maskId } ?: return; val m = l.mask ?: return
        l.mask = m.with(parts = m.parts.mapIndexed { i, p -> if (i == view.maskPart) q else p }); view.refresh(live) }

    private fun pieceNow(): Part? = view.pLayers.firstOrNull { it.id == maskId }?.mask?.parts?.getOrNull(view.maskPart)

    private fun pieceTools(l: PLayer, q: Part) {
        fun change(what: String, b: () -> Unit) { pushHistory("${l.name}: $what"); b(); touched(); showMaskPanel() }
        fun s(name: String, lo: Int, hi: Int, v: Int, rest: Int, colors: IntArray? = null, set: (Int, Part) -> Part) = slide(name, lo, hi, v, rest, colors, onStart = { pushHistory("${l.name}: ${name.lowercase()}") }, onDone = { touched(); view.refresh() }) { x -> pieceNow()?.let { setPiece(set(x, it), true) } }
        fun p(q: Part, i: Int, v: Float) = q.with(p = q.p.copyOf().also { it[i] = v })
        section(q.by.label)
        view.onTapPoint = null
        when {
            q.by.painted -> {
                val hands = (if (q.by == By.OBJECT) listOf(3 to "Tap") else listOf(0 to "Look")) + listOf(1 to "Paint", 2 to "Erase")
                if (q.by == By.OBJECT && view.maskHand == 0) view.maskHand = 3
                if (q.by == By.BRUSH && view.maskHand == 0) view.maskHand = 1
                pickRow(if (q.by == By.BRUSH) hands.drop(1) else hands, view.maskHand) { view.maskHand = it; showMaskPanel(); view.refresh() }
                if (view.maskHand == 1 || view.maskHand == 2) brushSliders(true)
                if (view.maskHand == 3) {
                    if (view.taps.isEmpty()) note("Tap the person or thing you mean. The first tap reads the photo; every tap after that is quick.")
                    else { pickRow(listOf(true to "Tap adds", false to "Tap takes away"), tapKeep) { tapKeep = it; showMaskPanel() }
                        pickStrip(listOf(0 to "Best guess", 1 to "Small part", 2 to "Larger part", 3 to "Whole thing"), tapReach) { tapReach = it; pushHistory("${l.name}: size"); runSelect() } }
                    view.onTapPoint = { pt -> if (view.taps.isEmpty()) tapReach = 0; view.taps.add(pt to (tapKeep || view.taps.isEmpty())); pushHistory("${l.name}: tap"); runSelect { view.taps.removeLastOrNull() } }
                }
                s("Feather", 0, 100, q.feather.toInt(), 0) { v, x -> x.with(p = floatArrayOf(v * 0.6f)) }.let { }
            }
            q.by == By.LINEAR -> note("The change is full behind the first line and gone at the second. Drag the ends or the middle; it catches at level and upright.")
            q.by == By.RADIAL -> s("Feather", 0, 100, (q.p[5] * 100).toInt(), 50) { v, x -> p(x, 5, v / 100f) }.let { }
            q.by == By.COLOR -> {
                if (q.p.size < 4) note("Tap the color on the photo. Tap more places to add their colors.")
                else s("Range", 2, 100, (q.p[0] * 200).toInt(), 40) { v, x -> p(x, 0, v / 200f) }
                view.onTapPoint = { pt -> val o = colorAt(pt); change("color") { setPiece(q.with(p = q.p + o)) } }
                if (q.p.size >= 4) row(btn("Start again") { change("colors") { setPiece(q.with(p = floatArrayOf(q.p[0]))) } })
            }
            q.by == By.LAMP -> {
                note("Drag the lamp to where the light should come from.")
                fun lamp(name: String, v: Int, rest: Int, i: Int, of: (Int) -> Float) = s(name, 0, 100, v, rest) { x, o -> p(o, i, of(x)).also { view.post { relight() } } }
                lamp("Closer to you", (q.p[2] * 100).toInt(), 45, 2) { it / 100f }
                lamp("How far it reaches", ((q.p[3] - 0.1f) / 1.5f * 100).toInt(), 40, 3) { 0.1f + it / 100f * 1.5f }
                lamp("Shadows", (q.p[4] * 100).toInt(), 70, 4) { it / 100f }
                // A lamp shows best when the rest is not as bright. An ordinary layer, so it can be changed or removed like any other.
                val room = view.pLayers.firstOrNull { it.kind == Kind.ADJUST && it.name == "Room" && it.mask == null }
                slide("Darken the rest", 0, 100, -(room?.grade?.get(P.EXPOSURE) ?: 0f).toInt(), 0, onStart = { pushHistory("Darken the rest"); if (view.pLayers.none { it.kind == Kind.ADJUST && it.name == "Room" && it.mask == null } && !full()) { val i = view.pLayers.indexOf(l).coerceAtLeast(0); view.pLayers.add(i, newAdjust("Room", Grade())); view.selectedPLayer = view.pLayers.indexOf(l) } },
                    onDone = { view.pLayers.firstOrNull { it.name == "Room" && it.mask == null && it.grade?.isNeutral == true }?.let { view.pLayers.remove(it); view.selectedPLayer = view.pLayers.indexOf(l) }; touched(); view.refresh() }) { v -> view.pLayers.firstOrNull { it.kind == Kind.ADJUST && it.name == "Room" && it.mask == null }?.grade?.set(P.EXPOSURE, -v.toFloat()); view.refresh(true) }
            }
            q.by == By.DISTANCE -> {
                val haze = intArrayOf(Tracks.lch(0.45f, 0.10f, 60f), Tracks.lch(0.80f, 0.05f, 240f))
                s("From", 0, 100, (q.p[0] * 100).toInt(), 0, haze) { v, x -> p(x, 0, min(v / 100f, x.p[1])) }
                s("To", 0, 100, (q.p[1] * 100).toInt(), 100, haze) { v, x -> p(x, 1, max(v / 100f, x.p[0])) }
                s("Softness", 1, 60, (q.p[2] * 100).toInt(), 20) { v, x -> p(x, 2, v / 100f) }
                note("0 is closest to you, 100 is farthest. Tap the photo to take what is that far away.")
                view.onTapPoint = { pt -> val b = view.image!!; val pl = q.plate; if (pl != null) { val at = l.toLocal(pt.x, pt.y); val v = pl.sample(at.x / l.lw, at.y / l.lh); change("distance") { setPiece(q.with(p = floatArrayOf((v - 0.08f).coerceAtLeast(0f), (v + 0.08f).coerceAtMost(1f), q.p[2]))) } } }
            }
            else -> {
                val gray = intArrayOf(Color.BLACK, Color.WHITE)
                s("From", 0, 100, (q.p[0] * 100).toInt(), 0, gray) { v, x -> p(x, 0, min(v / 100f, x.p[1])) }
                s("To", 0, 100, (q.p[1] * 100).toInt(), 100, gray) { v, x -> p(x, 1, max(v / 100f, x.p[0])) }
                s("Softness", 1, 60, (q.p[2] * 100).toInt(), 16) { v, x -> p(x, 2, v / 100f) }
                view.onTapPoint = { pt -> val c = photoColor(pt); val v = Planes.luma(c); change("light") { setPiece(q.with(p = floatArrayOf((v - 0.1f).coerceAtLeast(0f), (v + 0.1f).coerceAtMost(1f), q.p[2]))) } }
            }
        }
        val more = view.pLayers.firstOrNull { it.id == maskId }!!.mask!!.parts.size > 1
        row(btn(if (q.invert) "Inverted" else "Invert") { change("invert") { setPiece(q.with(invert = !q.invert)) } },
            *(if (more) arrayOf<View>(btn("Remove this part") { change("part removed") { l.mask = l.mask!!.with(parts = l.mask!!.parts.filterIndexed { i, _ -> i != view.maskPart }); view.maskPart = 0; view.refresh() } }) else emptyArray()))
    }

    /** The photo's own color around a point, averaged over a few pixels. */
    private fun photoColor(pt: PointF): Int { val b = view.image!!; val r = max(1, (3 / view.scaleNow()).toInt()); var n = 0; var x = 0; var y = 0; var z = 0
        for (j in -2..2) for (i in -2..2) { val c = b.getPixel((pt.x + i * r / 2f).toInt().coerceIn(0, b.width - 1), (pt.y + j * r / 2f).toInt().coerceIn(0, b.height - 1)); n++; x += Color.red(c); y += Color.green(c); z += Color.blue(c) }
        return Color.rgb(x / n, y / n, z / n) }

    private fun colorAt(pt: PointF): FloatArray { val c = photoColor(pt); return FloatArray(3).also { Guide.lab(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f, it) } }

    private fun maskMenu(l: PLayer) = choose(l.name, listOf("Rename", "Duplicate", if (l.visible) "Hide" else "Show", if (l.mask!!.invert) "Undo the inversion" else "Invert the whole mask", "Lift to a layer", "Cut out this part", "Remove this from the photo", "Delete the mask")) { i ->
        fun change(what: String, b: () -> Unit) { pushHistory("${l.name}: $what"); b(); touched(); view.refresh(); showMaskPanel() }
        when (i) {
            0 -> ask("Mask name", l.name) { n -> change("rename") { l.name = n } }
            1 -> if (!full()) change("duplicate") { val t = l.twin(); view.pLayers.add(view.pLayers.indexOf(l) + 1, t); maskId = t.id }
            2 -> change(if (l.visible) "hide" else "show") { l.visible = !l.visible }
            3 -> change("invert") { l.mask = l.mask!!.with(invert = !l.mask!!.invert) }
            7 -> change("delete") { view.pLayers.remove(l); maskId = null }
            else -> { val b = view.image!!; runWork("Reading the mask") { val m = Compositor.maskPicture(b, l); runOnUiThread { when (i) { 4 -> liftSelection(m); 5 -> { selectTool("cutout"); view.setCut(m); toast("Loaded in Cutout; press Apply cut") }; else -> removeSelection(m) } } } }
        }
    }

    private fun runSelect(onFail: () -> Unit = {}) {
        val src = view.image ?: return; val all = view.taps.toList(); val reach = tapReach
        if (all.isEmpty()) return
        runWork("Selecting", onFail = { history.drop(); refreshHistoryButtons(); onFail(); view.invalidate() }) {
            val m = PLayer.plateOf(Ai.selectTaps(this, src, all, reach))
            runOnUiThread { pieceNow()?.let { setPiece(it.with(plate = m)) }; touched(); showMaskPanel() }
        }
    }

    private fun inverted(m: Bitmap): Bitmap {
        val p = IntArray(m.width * m.height); m.getPixels(p, 0, m.width, 0, 0, m.width, m.height)
        for (i in p.indices) { val v = 255 - (p[i] and 255); p[i] = Color.rgb(v, v, v) }
        return Bitmap.createBitmap(p, m.width, m.height, Bitmap.Config.ARGB_8888)
    }

    /** Copy what is selected into its own photo layer, in the same place. */
    private fun liftSelection(sel: Bitmap) {
        if (full()) return
        val src = view.image!!
        pushHistory("Lift selection")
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
        view.copying = removeHow != "remove"
        if (removeHow != "remove") { healPanel(); return }
        val ai = Pack.has(this, Pack.LAMA)
        panelStart("Remove", "Paint over what should disappear. Two fingers zoom in on small marks.", headBtn("Clear") { view.clearMask() })
        removeRow(); section("Brush"); brushSliders(false)
        if (ai) row(btn("From nearby") { removePainted(false) }, btn("Remove it (AI)", true) { removePainted(true) })
        else row(btn("Remove it", true) { removePainted(false) })
        note(if (ai) "AI invents what was behind and suits people and objects. From nearby copies real texture around the mark and suits spots, wires and even ground."
            else "Fills with real texture from around the mark. The AI pack, on the home screen, adds a second way for large objects.")
        row(btn(if (autoRemove) "Remove on lift: on" else "Remove on lift: off") { autoRemove = !autoRemove; showRemovePanel() })
        view.onStrokeEnd = { if (autoRemove && view.maskHasPaint()) removePainted(ai) }
    }

    private var removeHow = "remove"
    private fun removeRow() = pickRow(listOf("remove" to "Remove", "heal" to "Heal", "clone" to "Clone"), removeHow) { removeHow = it; view.clearMask(); view.copyShift = null; showRemovePanel() }

    /** Both cover a spot with real pixels of this photo the moment the finger lifts. */
    private fun healPanel() {
        val heal = removeHow == "heal"
        panelStart(if (heal) "Heal" else "Clone", if (heal) "Paint over a spot: texture comes from a place that fits, light and color stay as they are here." else if (view.copyFrom == null) "Choose the place to copy from, then paint." else "Paint. The cross shows where it copies from.")
        removeRow(); section("Brush"); brushSliders(false)
        slide("Soft edge", 0, 100, (view.brushSoft * 100).toInt(), 35) { view.brushSoft = it / 100f }
        row(btn(if (view.copyFrom == null) "Choose the source" else "Another source", !heal && view.copyFrom == null) { toast("Tap the place to copy from"); view.pickOnce = { p -> view.copyFrom = p; view.copyShift = null; showRemovePanel(); view.invalidate() } },
            *(if (heal && view.copyFrom != null) arrayOf<View>(btn("Find it for me") { view.copyFrom = null; view.copyShift = null; showRemovePanel(); view.invalidate() }) else emptyArray()))
        view.onStrokeEnd = { if (view.maskHasPaint()) { val m = Imaging.copy(view.mask!!)
            if (!heal && view.copyFrom == null) { view.clearMask(); toast("Choose the place to copy from first") } else { val src = view.image!!; val o = view.copyShift; val soft = view.brushSoft; pushHistory(if (heal) "Heal" else "Clone")
                runWork(if (heal) "Healing" else "Cloning", onFail = { history.drop(); refreshHistoryButtons(); view.clearMask() }) { val r = Imaging.heal(src, m, o, heal, soft)
                    if (r == null) runOnUiThread { history.drop(); refreshHistoryButtons(); view.clearMask(); toast(if (o == null) "No place that fits was found. Choose a source, or use Remove" else "The source lies outside the photo") } else land(r.first) { view.clearMask(); showPanel() } } } } }
    }

    private fun removePainted(ai: Boolean) {
        if (!view.maskHasPaint()) { toast("Paint over something first"); return }
        fillWith(Imaging.copy(view.mask!!), ai)
    }

    private fun fillWith(m: Bitmap, ai: Boolean) {
        val src = view.image!!
        pushHistory("Remove")
        runWork("Removing", onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = if (ai) Ai.inpaintAi(this, src, m) else Imaging.inpaint(src, m)
            land(out) { showPanel() }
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
        runWork("Cutting out", onFail = { history.drop(); refreshHistoryButtons() }) { val r = Imaging.applyAlphaMask(src, m); land(r) { showCutoutPanel() } }
    }

    /** The subject on its own layer above the whole photo: blur, darken or replace what is behind it. */
    private fun cutToLayer() { val m = view.alphaMask ?: run { toast("Cut something first"); return }; liftSelection(m) }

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
            if (apply) land(out) { focus = null } else runOnUiThread { showPreview(out) }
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

    /** The document as it was before the crop tool opened the whole photo for the frame to move on. */
    private var folded: EditorState? = null
    /** The document as it counts: with the frame that was last applied. */
    private fun live(): EditorState = folded ?: state()

    /** The same document through another frame. */
    private fun reframed(s: EditorState, c: Crop): EditorState {
        val m = Matrix(); s.ground.crop.matrix().invert(m); m.postConcat(c.matrix())
        val ls = s.layers.map { it.snap() }; val ts = s.texts.map { it.copy() }.toMutableList()
        Frames.carry(m, s.ground.crop.w, s.ground.crop.h, c.w, c.h, ls, ts)
        return EditorState(Ground(s.ground.raw, c, s.ground.link, s.ground.dev), ls, ts, s.selected)
    }

    /** Open the crop tool on the whole photo, with the frame where it was left: what was cut off can come back. */
    private fun unfold() {
        val s = state(); val c = s.ground.crop
        if (c == c.open()) return
        runWork("Opening the frame") { val o = reframed(s, c.open()); o.base
            runOnUiThread { if (tool != "crop") return@runOnUiThread; show(o); folded = s; frameAt(c); showCropPanel() } }
    }

    private fun frameAt(c: Crop) { view.cropRatio = null; view.cropAngle = c.angle; view.cropRect = RectF(c.l.toFloat(), c.t.toFloat(), (c.l + c.w).toFloat(), (c.t + c.h).toFloat()); view.invalidate() }

    /** The frame as it is drawn now. */
    private fun drawn(): Crop { val o = ground.crop.open(); val r = view.cropRect ?: return o
        val l = Math.round(r.left).coerceIn(0, o.tw - 1); val t = Math.round(r.top).coerceIn(0, o.th - 1)
        return o.copy(angle = view.cropAngle, l = l, t = t, w = Math.round(r.width()).coerceIn(1, o.tw - l), h = Math.round(r.height()).coerceIn(1, o.th - t)) }

    private fun rotate90() = again("Turn") { it.turned() }
    private fun flipH() = again("Flip") { it.mirrored() }

    private fun again(label: String, change: (Crop) -> Crop) {
        val was = live(); val now = state(); val c = change(drawn())
        runWork(label) { val n = reframed(now, c); n.base
            runOnUiThread { history.push(was, label); show(n); touched(); showCropPanel(); unfold() } }
    }

    private fun applyCrop() {
        val was = live(); val now = state(); val c = drawn()
        if (c == was.ground.crop) { toast("The frame already holds this photo"); return }
        runWork("Cropping") { val n = reframed(now, c); n.base
            runOnUiThread { history.push(was, "Crop"); show(n); touched(); selectTool("looks") } }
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
            land(out, m) { view.moveGround = null; view.refresh(); showMovePanel() }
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
        if (Ai.best && Pack.has(this, Pack.SCUNET) && b.width.toLong() * b.height > 2_000_000) note("Best takes several minutes on a photo this large. Quick needs about a tenth of that.")
        section("Size, now ${b.width} x ${b.height}")
        val can = listOf(2, 4).filter { f -> Ai.canEnlarge(this, b.width, b.height, f) }
        if (can.isEmpty()) note("This photo is already as large as this phone's memory can enlarge. Crop it first to enlarge a part.")
        else { row(*can.map { f -> btn("${f}x, ${b.width * f} x ${b.height * f}") { enlarge(f) } }.toTypedArray()); note("Enlarging redraws detail, so faces and small print can change; check them close up.") }
    }

    private fun cleanNoise() {
        val src = view.image!!; pushHistory("Clean noise")
        runWork("Cleaning", canStop = true, onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = Ai.clean(this, src) { done, all -> sayProgress("Cleaning, $done of $all"); !stopped }
            if (out == null) runOnUiThread { history.drop(); refreshHistoryButtons(); toast("Stopped; the photo is as it was") }
            else land(Imaging.mix(src, out, cleanBy / 100f)) { cleaned = Triple(src, out, view.image!!); showEnlargePanel() }
        }
    }

    private fun mixClean(from: Bitmap, clean: Bitmap) {
        val t = cleanBy
        runWork("Mixing") { land(Imaging.mix(from, clean, t / 100f)) { cleaned = Triple(from, clean, view.image!!); showEnlargePanel() } }
    }

    private fun enlarge(f: Int) {
        val src = view.image!!; pushHistory("Enlarge ${f}x"); cleaned = null
        runWork("Enlarging", canStop = true, onFail = { history.drop(); refreshHistoryButtons() }) {
            val out = Ai.upscale(this, src, f) { done, all -> sayProgress("Enlarging, $done of $all"); !stopped }
            if (out == null) { runOnUiThread { history.drop(); refreshHistoryButtons(); toast("Stopped; the photo is as it was") }; return@runWork }
            land(out) {
                // Layers live in photo pixels: they grow with the photo.
                val k = out.width / src.width.toFloat()
                for (l in view.pLayers) { l.cx *= k; l.cy *= k; l.scale *= k }
                view.brushRadiusImg *= k; view.refresh(); showEnlargePanel(); toast("Now ${out.width} x ${out.height}")
            }
        }
    }

    // ---------- history ----------

    private fun state() = EditorState(ground, view.pLayers.map { it }, view.layers.map { it }, view.selectedPLayer)

    private fun pushHistory(label: String = tools.firstOrNull { it.first == tool }?.second ?: "Edit") {
        if (view.image == null) return
        history.push(live(), label); refreshHistoryButtons()
        val now = live(); quietly { history.trim(now) }
    }

    private fun restore(s: EditorState) {
        show(s); dirty = true; refreshHistoryButtons(); refreshLayerStrip(); showPanel()
        if (tool == "crop") unfold()
    }

    private fun goTo(step: Int, label: String) { if (working) return; val now = live(); runWork(label) { val s = history.go(step, now); s?.base; runOnUiThread { s?.let { restore(it) } } } }
    fun undo() { if (history.canUndo) goTo(history.depth - 1, "Undo") }
    fun redo() { if (history.canRedo) goTo(history.depth + 1, "Redo") }

    private val clock = java.text.SimpleDateFormat("MMM d, h:mm a", java.util.Locale.US)

    private fun showHistoryPanel() {
        panelStart("History", null, headBtn("Keep this version") { ask("Name this version", "Version ${versions.size + 1}") { n -> keepVersion(n) } })
        if (versions.isNotEmpty()) {
            section("Versions")
            for (v in versions.asReversed()) put(line(v.name, clock.format(v.at), false) { openVersion(v) }.apply { setOnLongClickListener { askForget(v); true } }, 4)
            note("Hold a version to forget it.")
        }
        section("Steps")
        val m = history.list; val now = history.depth
        for (i in m.indices.reversed()) put(line(m[i].label, clock.format(m[i].at), i == now, i > now) { goTo(i, "Going to that step") }, 4)
    }

    /** One line to tap: what on the left, when on the right. */
    private fun line(what: String, whenWas: String, chosen: Boolean, later: Boolean = false, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(44); padAll(12, 8, 12, 8); isSelected = chosen; contentDescription = what
        background = pressBg(if (chosen) Pal.accentSoft else Pal.card, if (chosen) Pal.accent else Pal.borderQuiet, 12); alpha = if (later) 0.55f else 1f
        addView(TextView(this@EditorActivity).apply { text = what; textSize = 14f; typeface = Type.uiMedium; setTextColor(if (chosen) Pal.accentBright else Pal.text); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        addView(TextView(this@EditorActivity).apply { text = whenWas; tSecondary(); textSize = 12f })
        setOnClickListener { onClick() }
    }

    private fun keepVersion(name: String) { val now = live()
        runWork("Keeping this version") { val v = Drafts.Version(name, System.currentTimeMillis(), synchronized(shelf) { shelf.json(now) }); runOnUiThread { versions = versions + v; dirty = true; toast("$name is kept with the draft"); showHistoryPanel() } } }

    private fun openVersion(v: Drafts.Version) { val now = live()
        runWork("Opening ${v.name}") { val s = shelf.state(v.state); s.base; runOnUiThread { history.push(now, "Opened ${v.name}"); restore(s) } } }

    private fun askForget(v: Drafts.Version) = AlertDialog.Builder(this).setMessage("Forget the version ${v.name}? The photo on screen stays as it is.")
        .setPositiveButton("Forget") { _, _ -> versions = versions - v; dirty = true; showHistoryPanel() }.setNegativeButton("Keep", null).show().let { }

    private fun refreshHistoryButtons() { undoBtn.alpha = if (history.canUndo) 1f else 0.35f; redoBtn.alpha = if (history.canRedo) 1f else 0.35f }

    // ---------- export / drafts / exit ----------

    private val out0 by lazy { Out.last(this) }
    private var outNow: Out? = null
    private var outMore = false
    private val source: Uri get() = Uri.fromFile(File(shelf.dir, "source"))
    /** The finished picture at full size, kept while the Save panel is open so every choice answers at once. */
    private var pressed: Bitmap? = null
    private var outRun = 0
    private val scale by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    private fun showExportPanel() {
        val b = view.image!!; val clear = Imaging.hasTransparency(b)
        // A see-through picture starts as PNG, whatever was used last.
        val o = outNow ?: out0.let { if (clear && it.format == Photos.Format.JPEG) it.copy(format = Photos.Format.PNG) else it }.also { outNow = it }
        fun set(n: Out) { outNow = n; showExportPanel() }
        val (w, h) = o.size(b.width, b.height)
        val go = btn("Save $w x $h", true) { export(o) }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)) }
        panelStart("Save", "Working out the file size", go)
        val size = panel.getChildAt(1) as TextView
        section("File")
        pickRow(Photos.Format.values().map { it to it.label }, o.format) { set(o.copy(format = it)) }
        if (clear && o.format == Photos.Format.JPEG) note("JPEG cannot be see-through: the empty part will be saved white.")
        if (o.format != Photos.Format.PNG) slide("Quality", 50, 100, o.quality, 95, onDone = { q -> set(outNow!!.copy(quality = q)) }) { outNow = outNow!!.copy(quality = it) }
        else note("PNG keeps every pixel exactly. The file is larger.")
        section("Size")
        val side = max(b.width, b.height)
        val sizes = (listOf(0 to "Full") + listOf(3840 to "4K", 2048 to "2048", 1440 to "1440", 1080 to "1080").filter { it.first < side } + (if (o.side != 0 && o.side !in listOf(3840, 2048, 1440, 1080)) listOf(o.side to "${o.side}") else emptyList()) + listOf(-1 to "Other"))
        pickStrip(sizes, if (o.side >= side) 0 else o.side) { x -> if (x >= 0) set(o.copy(side = x)) else ask("Longest side, in pixels", "${min(side, 1600)}") { t -> t.toIntOrNull()?.let { set(o.copy(side = it.coerceIn(64, side))) } ?: toast("Type a number") } }
        if (!outMore) row(btn("Details, border, signature") { outMore = true; showExportPanel() })
        if (outMore) {
            if (Photos.hasDetails(this, source)) { section("Camera details"); pickRow(listOf(Out.KEEP to "Keep", Out.NO_PLACE to "Without the place", Out.NONE to "Remove"), o.details) { set(o.copy(details = it)) } }
            section("Border"); pickRow(listOf(0 to "None", 1 to "White", 2 to "Black"), o.border) { set(o.copy(border = it)) }
            if (o.border != 0) slide("Width", 1, 15, o.borderSize, 4, onDone = { q -> set(outNow!!.copy(borderSize = q)) }) { outNow = outNow!!.copy(borderSize = it) }
            section("Signature")
            row(btn(if (o.sign.isBlank()) "Add your name" else o.sign) { ask("Your name, small, in the corner", o.sign) { set(o.copy(sign = it.take(40))) } }, *(if (o.sign.isNotBlank()) arrayOf<View>(btn("Remove") { set(o.copy(sign = "")) }) else emptyArray()))
        }
        weigh(o, size)
    }

    /** Write the file for real, off to the side, and say how large it is. */
    private fun weigh(o: Out, into: TextView) {
        val run = ++outRun; val s = live(); val sc = Scene(s.base, s.layers.map { it.snap() }, s.texts.map { it.copy() })
        try { scale.execute { if (run != outRun) return@execute
            val t = try { val f = pressed ?: Compositor.full(sc).also { if (run == outRun || tool == "export") pressed = it }
                if (run != outRun) return@execute
                Exports.words(Exports.bytes(Exports.finish(f, o), o)) } catch (e: Throwable) { null }
            runOnUiThread { if (run == outRun) into.text = if (t == null) "" else "The file will be $t" } } } catch (e: java.util.concurrent.RejectedExecutionException) { }
    }

    private fun export(o: Out) {
        if (Photos.needsGrant(this)) { requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 41); toast("Allow storage once, then press Save again"); return }
        val s = live(); val sc = Scene(s.base, s.layers.map { it.snap() }, s.texts.map { it.copy() }); o.keep(this)
        saveDraftNow(); dirty = false
        runWork("Saving your photo") {
            val b = Exports.finish(pressed ?: Compositor.full(sc), o); val src = source
            val r = Photos.save(this, b, "Candor_${System.currentTimeMillis()}", o.format, o.quality, if (o.details != Out.NONE && Photos.hasDetails(this, src)) Photos.Details(src, o.details == Out.KEEP) else null)
            if (r != null) Drafts.noteExport(shelf.dir, r.bytes, r.sha)
            val lost = r != null && !r.details && o.details != Out.NONE && Photos.hasDetails(this, src)
            runOnUiThread { if (r != null) Photos.savedDialog(this, "Photo saved", "In your gallery, in the Candor folder: ${b.width} x ${b.height}, ${Exports.words(r.bytes)}." + if (lost) " This phone could not write the camera details into this kind of file." else "", listOf(r.uri), o.format.mime) else toast("Save failed") }
        }
    }

    private fun saveDraftNow() {
        if (view.image == null) return
        val s = live(); val now = EditorState(s.ground, s.layers.map { it.snap() }, s.texts.map { it.copy() }, s.selected); val vs = versions; val sh = shelf
        quietly { try { Drafts.save(sh, now, history, vs) } catch (e: Throwable) { android.util.Log.w("CANDOR", "draft", e) /* the last good draft stays */ } }
    }

    private fun exitEditor() {
        if (view.image != null && (dirty || !File(shelf.dir, "draft.json").exists())) { saveDraftNow(); dirty = false; toast("Draft saved") }
        finish()
    }

    @Deprecated("Deprecated in Java") override fun onBackPressed() { if (tool == "export" || tool == "history") selectTool("looks") else exitEditor() }

    override fun onPause() { super.onPause(); if (dirty) { saveDraftNow(); dirty = false } }

    override fun onDestroy() {
        // Queued draft writes finish on their own thread; then the scratch folder goes.
        val dir = histDir; quietly { dir.deleteRecursively() }; outRun++; scale.shutdown()
        if (::shelf.isInitialized) { val sh = shelf; quietly { sh.close() } }
        super.onDestroy()
    }
}
