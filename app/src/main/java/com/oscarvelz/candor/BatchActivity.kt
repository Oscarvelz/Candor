package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.oscarvelz.candor.engine.Auto
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.P
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What to do to every photo of a batch. */
data class BatchPlan(
    val look: Grade? = null, val strength: Int = 100, val autoLight: Boolean = false,
    val shape: Float? = null, val side: Int = 0, val cut: Int = 0,      // cut: 0 no, 1 see-through, 2 on white
    val format: Photos.Format = Photos.Format.JPEG, val quality: Int = 95, val details: Int = Out.KEEP, val lookId: String? = null,
    /** A whole copied or saved edit, laid on each photo; its subject and sky masks are found in each one. */
    val kit: String? = null
)

object Batch {
    /** One photo through the plan. The same code makes the tiles on screen and the files. */
    fun run(ctx: Context, src: Bitmap, p: BatchPlan, side: Int = p.side): Bitmap {
        var b = src
        p.shape?.let { b = cropTo(b, it) }
        if (side > 0 && max(b.width, b.height) > side) { val k = side / max(b.width, b.height).toFloat(); b = Frames.sized(b, (b.width * k).roundToInt().coerceAtLeast(1), (b.height * k).roundToInt().coerceAtLeast(1)) }
        val layers = ArrayList<PLayer>()
        fun add(g: Grade, op: Int) = layers.add(PLayer(layers.size.toLong(), "", Drafts.BLANK, Drafts.BLANK, null, b.width / 2f, b.height / 2f, 1f, 0f, opacity = op, kind = Kind.ADJUST, grade = g, lw = b.width, lh = b.height))
        if (p.autoLight) { val t = Mips.fit(b, 300); val px = IntArray(t.width * t.height); t.getPixels(px, 0, t.width, 0, 0, t.width, t.height); add(Auto.of(px), 255) }
        if (p.kit != null) { if (p.strength > 0) layers.addAll(Kits.lay(ctx, org.json.JSONArray(p.kit), b, null).layers.onEach { it.opacity = it.opacity * p.strength / 100 }) }
        else p.look?.let { if (p.strength > 0) add(it, p.strength * 255 / 100) }
        if (p.cut > 0) {
            val m = if (Pack.has(ctx, Pack.ISNET)) Ai.cutoutGeneral(ctx, b) else Imaging.autoCutMask(b, 26)
            b = Imaging.applyAlphaMask(b, m)
        }
        var out = if (layers.isEmpty()) b else Compositor.full(Scene(b, layers))
        if (p.cut == 2 || (p.cut == 1 && p.format == Photos.Format.JPEG)) out = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888).also { val c = Canvas(it); c.drawColor(Color.WHITE); c.drawBitmap(out, 0f, 0f, null) }
        return out
    }

    /** Crop to a page shape around what matters in the photo. */
    fun cropTo(b: Bitmap, shape: Float): Bitmap {
        val a = b.width / b.height.toFloat()
        val w = if (a > shape) (b.height * shape).roundToInt().coerceIn(1, b.width) else b.width
        val h = if (a > shape) b.height else (b.width / shape).roundToInt().coerceIn(1, b.height)
        if (w == b.width && h == b.height) return b
        val f = CollageArt.interest(b)
        val x = (f.x * b.width - w / 2f).toInt().coerceIn(0, b.width - w); val y = (f.y * b.height - h / 2f).toInt().coerceIn(0, b.height - h)
        return Bitmap.createBitmap(b, x, y, w, h)
    }
}

/**
 * One edit for many photos: choose it once, see it on all of them, save them
 * together. A photo that is tapped can go its own way, file included.
 */
class BatchActivity : Desk() {
    companion object { const val EXTRA_URIS = "uris"; const val MAX = 100 }

    private class Item(val uri: Uri, val small: Bitmap, val tile: Tile) { var on = true; var own: BatchPlan? = null }
    private val items = ArrayList<Item>()
    var plan = BatchPlan(); private set
    private var one: Item? = null
    /** What the panel shows and changes: the tapped photo's own plan, or the one for all. */
    private val use: BatchPlan get() = one?.let { it.own ?: plan } ?: plan
    private fun set(p: BatchPlan) { val o = one; if (o != null) { o.own = p.takeIf { it != plan }; o.tile.dot = o.own != null } else plan = p }
    private lateinit var grid: LinearLayout
    private var run = 0; private var tab = "look"; private var lookScroll = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); dressWindow()
        val top = topBar("Batch") { finish() }
        top.addView(saveBtn("Save all") { saveAll() })
        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(8, 8, 8, 8) }
        val canvas = FrameLayout(this).apply { background = cardBg(Pal.bgDeep, Pal.borderQuiet, 20); clipToOutline = true
            addView(ScrollView(this@BatchActivity).apply { addView(grid); isVerticalScrollBarEnabled = false }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        layOut(top, canvas, null, 1.35f, 1f)
        val uris = intent.getStringArrayExtra(EXTRA_URIS)?.map { Uri.parse(it) }?.take(MAX) ?: emptyList()
        runWork("Loading photos", onFail = { finish() }) {
            val got = ArrayList<Pair<Uri, Bitmap>>()
            for ((i, u) in uris.withIndex()) { sayProgress("Loading photos, ${i + 1} of ${uris.size}"); try { Photos.decode(this, u, 360)?.let { got.add(u to it) } } catch (e: Exception) { } }
            runOnUiThread { if (got.isEmpty()) { toast("Could not open those photos"); finish() } else { fill(got); if (got.size < uris.size) toast("${uris.size - got.size} could not be opened") } }
        }
    }

    fun fill(got: List<Pair<Uri, Bitmap>>) {
        val cols = if (got.size <= 4) 2 else if (got.size <= 12) 3 else 4
        val gap = dp(8); val room = (if (wide) resources.displayMetrics.widthPixels - dp(430) else resources.displayMetrics.widthPixels) - dp(36)
        val w = (room - gap * (cols - 1)) / cols
        var row: LinearLayout? = null
        for ((i, g) in got.withIndex()) {
            if (i % cols == 0) { row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = full(if (i == 0) 0 else 6) }; grid.addView(row) }
            val t = Tile(this, "$i", "${i + 1}", w, w).apply { picture = g.second; layoutParams = LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = if (i % cols == cols - 1) 0 else gap } }
            val it2 = Item(g.first, g.second, t); items.add(it2)
            t.setOnClickListener { pick(if (one === it2) null else it2) }
            row!!.addView(t)
        }
        showPanel()
    }

    private fun pick(i: Item?) { one?.tile?.chosen = false; one = i; i?.tile?.chosen = true; showPanel() }

    private fun change(p: BatchPlan) { set(p); showPanel(); redraw() }

    private fun redraw() {
        val r = ++run; val list = (one?.let { listOf(it) } ?: items).map { it to (it.own ?: plan) }
        quietly { for ((i, p) in list) { if (r != run) return@quietly
            // The cutout is a slow model: the tiles leave it out and the panel says so.
            val b = Batch.run(this, i.small, p.copy(cut = 0), 0); runOnUiThread { if (r == run) i.tile.picture = b } } }
    }

    private fun showPanel() {
        val n = items.count { it.on }
        val o = one; val u = use
        if (o == null) panelStart(if (n == items.size) "$n photos" else "$n of ${items.size} photos", "Tap a photo to change only that one, or leave it out.")
        else panelStart("Photo ${items.indexOf(o) + 1}", if (!o.on) "Left out of this batch." else if (o.own == null) "Same as the others, until you change something here." else "Goes its own way.",
            *listOfNotNull(if (o.own != null) headBtn("Same as all") { o.own = null; o.tile.dot = false; showPanel(); redraw() } else null,
                headBtn(if (o.on) "Leave out" else "Bring back") { o.on = !o.on; o.tile.alpha = if (o.on) 1f else 0.28f; showPanel() }, headBtn("Done") { pick(null) }).toTypedArray())
        pickRow(listOf("look" to "Look", "frame" to "Shape", "file" to "File"), tab) { tab = it; showPanel() }
        when (tab) {
            "look" -> {
                section("Light")
                pickRow(listOf(false to "As it is", true to "Auto for each photo"), u.autoLight) { change(u.copy(autoLight = it)) }
                section("Look")
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val tiles = ArrayList<Pair<Tile, com.oscarvelz.candor.engine.Look?>>(); val copied = Kits.copied(this)?.let { com.oscarvelz.candor.engine.Look("copied", "Copied settings", "Mine", Grade(), it.toString()) }
                for (l in listOfNotNull(null, copied).let { listOf<com.oscarvelz.candor.engine.Look?>(null) + it } + Recipes.all(this)) { val t = Tile(this, l?.id ?: "none", l?.name ?: "None", dp(70), dp(70)).apply { chosen = u.lookId == l?.id
                    layoutParams = LinearLayout.LayoutParams(dp(70), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }; setOnClickListener { change(u.copy(look = l?.grade, lookId = l?.id, kit = l?.kit)) } }; r.addView(t); tiles.add(t to l) }
                val st = strip(r); st.setOnScrollChangeListener { _, x, _, _, _ -> lookScroll = x }; put(st, 8); st.post { st.scrollTo(lookScroll, 0) }
                if (u.look != null) slide("Strength", 0, 100, u.strength, 100, onDone = { redraw() }) { set(use.copy(strength = it)) }
                val first = o?.small ?: items.firstOrNull { it.on }?.small ?: return
                quietly { val b = Mips.fit(first, 150); for ((t, g) in tiles) { val p = if (g == null) b else if (g.kit != null) Compositor.full(Scene(b, Kits.lay(this, org.json.JSONArray(g.kit), b, null, find = false).layers)) else Develops.whole(b, g.grade); runOnUiThread { t.picture = p } } }
            }
            "frame" -> {
                section("Shape")
                pickStrip(listOf<Pair<Float?, String>>(null to "Keep", 1f to "1:1", 0.8f to "4:5", 0.75f to "3:4", 9 / 16f to "9:16", 1.5f to "3:2", 16 / 9f to "16:9"), u.shape) { change(u.copy(shape = it)) }
                note("Each photo is framed around its own detail.")
                section("Background")
                pickRow(listOf(0 to "Keep", 1 to "Clear", 2 to "White"), u.cut) { change(u.copy(cut = it, format = if (it == 1 && u.format == Photos.Format.JPEG) Photos.Format.PNG else u.format)) }
                if (u.cut > 0) note("The background is removed while saving; the tiles do not show it." + if (Pack.has(this, Pack.ISNET)) "" else " Without the AI pack this only works on plain backdrops.")
            }
            else -> {
                section("Format")
                pickRow(Photos.Format.values().map { it to it.label }, u.format) { change(u.copy(format = it)) }
                if (u.format != Photos.Format.PNG) slide("Quality", 50, 100, u.quality, 95) { set(use.copy(quality = it)) }
                section("Longest side")
                pickRow(listOf(0 to "Full", 2048 to "2048", 1440 to "1440", 1080 to "1080"), u.side) { change(u.copy(side = it)) }
                section("Camera details")
                pickRow(listOf(Out.KEEP to "Keep", Out.NO_PLACE to "Without the place", Out.NONE to "Remove"), u.details) { change(u.copy(details = it)) }
            }
        }
    }

    private fun saveAll() {
        val list = items.withIndex().filter { it.value.on }.map { Triple(it.index + 1, it.value.uri, it.value.own ?: plan) }
        if (list.isEmpty()) { toast("Every photo is left out"); return }
        if (Photos.needsGrant(this)) { requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 43); toast("Allow storage once, then press Save all again"); return }
        val stamp = System.currentTimeMillis()
        run++                                   // no more tile work while files are written
        runWork("Saving 1 of ${list.size}", canStop = true) {
            val done = ArrayList<Uri>(); val bad = ArrayList<Int>()
            for ((k, it) in list.withIndex()) { val p = it.third
                if (stopped) break
                sayProgress("Saving ${k + 1} of ${list.size}")
                val uri = try { Photos.decode(this, it.second)?.let { b -> Photos.save(this, Batch.run(this, b, p), "Candor_${stamp}_${"%03d".format(it.first)}", p.format, p.quality, if (p.details == Out.NONE || !Photos.hasDetails(this, it.second)) null else Photos.Details(it.second, p.details == Out.KEEP))?.uri } }
                    catch (e: Exception) { null } catch (e: OutOfMemoryError) { null }
                if (uri != null) done.add(uri) else bad.add(it.first)
            }
            val left = list.size - done.size - bad.size
            runOnUiThread {
                val msg = buildString { append("${done.size} of ${list.size} saved in your gallery, in the Candor folder.")
                    if (bad.isNotEmpty()) append(" Not saved: photo ${bad.joinToString(", ")}."); if (left > 0) append(" $left not started, because you stopped.") }
                if (done.isEmpty()) android.app.AlertDialog.Builder(this).setTitle("Nothing saved").setMessage(msg).setPositiveButton("OK", null).show()
                else Photos.savedDialog(this, "Batch saved", msg, done, if (list.map { it.third.format }.distinct().size == 1) list[0].third.format.mime else "image/*")
            }
        }
    }
}
