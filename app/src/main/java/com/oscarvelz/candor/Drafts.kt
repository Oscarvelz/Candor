package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.Mode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * The pictures of one draft. Each is written once, under its own name, and
 * the steps of the history point at it. The photo that was picked is kept as
 * the very file it came in ("source"), so opening a draft starts from the
 * same bytes every time.
 */
class Shelf(val dir: File, val ctx: Context) {
    private val names = java.util.IdentityHashMap<Bitmap, Pair<String, Int>>()
    private val open = HashMap<String, java.lang.ref.WeakReference<Bitmap>>()
    private val asked = HashSet<String>()

    /** Tell the shelf that this bitmap is the picked file itself. */
    @Synchronized fun knowSource(b: Bitmap) { names[b] = "source" to 0; open["source"] = java.lang.ref.WeakReference(b) }

    // ---- a RAW source ----

    private var raw: RawFile? = null
    private val developed = LinkedHashMap<RawDev, java.lang.ref.WeakReference<Bitmap>>()
    /** The RAW file this draft stands on, or null when the source is an ordinary picture. */
    @Synchronized fun rawFile(): RawFile? = raw ?: File(dir, "source").takeIf { it.exists() && Raw.isRaw(ctx, android.net.Uri.fromFile(it)) }?.let { RawFile(ctx, it) }?.also { raw = it }
    @Synchronized fun develop(d: RawDev): Bitmap { developed[d]?.get()?.let { return it }
        val r = rawFile() ?: throw java.io.IOException("The RAW file of this draft is missing"); return r.develop(d).also { developed[d] = java.lang.ref.WeakReference(it) } }
    @Synchronized fun close() { raw?.close(); raw = null }

    @Synchronized fun put(b: Bitmap, version: Int = 0): String {
        names[b]?.let { if (it.second == version && (File(dir, it.first).exists())) { asked.add(it.first); return it.first } }
        val name = "px-${System.nanoTime()}.${if (b.config == Bitmap.Config.RGBA_F16) "deep" else "png"}"
        val t = File(dir, "$name.tmp")
        FileOutputStream(t).use { o -> if (name.endsWith("deep")) Deep.write(b, o) else if (!b.compress(Bitmap.CompressFormat.PNG, 100, o)) throw java.io.IOException("The draft could not be written") }
        if (!t.renameTo(File(dir, name))) { t.delete(); throw java.io.IOException("The draft could not be written") }
        names[b] = name to version; open[name] = java.lang.ref.WeakReference(b); asked.add(name)
        return name
    }

    private val plates = java.util.IdentityHashMap<com.oscarvelz.candor.engine.Plate, String>()

    /** Mask pieces are never changed, only replaced, so each is written once. */
    @Synchronized fun put(p: com.oscarvelz.candor.engine.Plate): String {
        plates[p]?.let { if (File(dir, it).exists()) { asked.add(it); return it } }
        val b = PLayer.bitmapOf(p); val n = put(b); names.remove(b); open.remove(n); plates[p] = n; return n
    }

    @Synchronized fun plate(name: String): com.oscarvelz.candor.engine.Plate {
        plates.entries.firstOrNull { it.value == name }?.let { return it.key }
        val b = BitmapFactory.decodeFile(File(dir, name).absolutePath) ?: throw java.io.IOException("A mask of this draft is missing")
        return PLayer.plateOf(b).also { plates[it] = name }
    }

    @Synchronized fun get(name: String): Bitmap {
        open[name]?.get()?.let { return it }
        val f = File(dir, name)
        val b = (if (name == "source") Photos.decode(ctx, android.net.Uri.fromFile(f)) else if (name.endsWith("deep")) f.inputStream().use { Deep.read(it) } else BitmapFactory.decodeFile(f.absolutePath)) ?: throw java.io.IOException("A picture of this draft is missing")
        names[b] = name to 0; open[name] = java.lang.ref.WeakReference(b); return b
    }

    /** Bytes of the pictures asked for since [begin]. */
    @Synchronized fun size(): Long = asked.sumOf { File(dir, it).length() }
    @Synchronized fun begin() = asked.clear()
    /** Delete pictures no step uses any more. */
    @Synchronized fun sweep(alsoKeep: Set<String>) { dir.listFiles()?.forEach { if ((it.name.startsWith("px-")) && it.name !in asked && it.name !in alsoKeep) it.delete() } }

    fun json(s: EditorState): JSONObject = JSONObject().apply {
        if (s.ground.dev != null) { put("raw", "source"); put("dev", s.ground.dev.json()) } else put("raw", put(s.ground.raw)); put("crop", s.ground.crop.json())
        val m = FloatArray(9); s.ground.link.getValues(m); put("link", JSONArray().also { a -> m.forEach { a.put(it.toDouble()) } })
        val ls = JSONArray(Drafts.playersToJson(s.layers))
        for ((i, l) in s.layers.withIndex()) { val o = ls.getJSONObject(i)
            if (l.kind == Kind.PHOTO) { o.put("px", put(l.bitmap)); if (l.srcBitmap !== l.bitmap) o.put("src", put(l.srcBitmap)) }
            l.alphaMask?.let { o.put("mask", put(it, l.maskVersion)) }
            l.mask?.let { m -> o.put("pieces", JSONArray().also { a -> m.parts.forEach { q -> a.put(JSONObject().apply { put("by", q.by.name); put("join", q.join.name); put("inv", q.invert); put("p", JSONArray().also { p -> q.p.forEach { p.put(it.toDouble()) } }); q.plate?.let { put("px", put(it)) } }) } }); o.put("piecesInv", m.invert) } }
        put("layers", ls); put("texts", JSONArray(Drafts.layersToJson(s.texts))); put("sel", s.selected)
    }

    fun state(o: JSONObject): EditorState {
        val dev = o.optJSONObject("dev")?.let { RawDev.of(it) }; val raw = if (dev != null) develop(dev) else get(o.getString("raw")); val c = Crop.of(o.getJSONObject("crop"))
        val a = o.getJSONArray("link"); val m = Matrix().apply { setValues(FloatArray(9) { a.getDouble(it).toFloat() }) }
        val ls = o.getJSONArray("layers"); val out = ArrayList<PLayer>()
        for (i in 0 until ls.length()) try { val x = ls.getJSONObject(i)
            Drafts.player(ctx, x, { if (x.has("px")) get(x.getString("px")) else null }, { if (x.has("src")) get(x.getString("src")) else null }, { if (x.has("mask")) get(x.getString("mask")) else null })?.let { l ->
                x.optJSONArray("pieces")?.let { a -> l.mask = com.oscarvelz.candor.engine.MaskSet((0 until a.length()).map { k -> val q = a.getJSONObject(k); val p = q.getJSONArray("p")
                    com.oscarvelz.candor.engine.Part(com.oscarvelz.candor.engine.By.valueOf(q.getString("by")), com.oscarvelz.candor.engine.Join.valueOf(q.getString("join")), q.getBoolean("inv"), FloatArray(p.length()) { p.getDouble(it).toFloat() }, if (q.has("px")) plate(q.getString("px")) else null) }, x.optBoolean("piecesInv")) }
                out.add(l.pieces()) }
        } catch (e: Exception) { /* one damaged layer does not take the others with it */ }
        return EditorState(Ground(raw, c, m, dev), out, Drafts.jsonToLayers(o.getJSONArray("texts").toString()), o.optInt("sel", -1))
    }
}

/** Deep bitmaps on disk: size, then half floats, packed lightly. */
object Deep {
    fun write(b: Bitmap, out: java.io.OutputStream) {
        val buf = java.nio.ByteBuffer.allocateDirect(b.rowBytes * b.height); b.copyPixelsToBuffer(buf); buf.rewind()
        val d = java.util.zip.Deflater(1); val z = java.util.zip.DeflaterOutputStream(out, d, 1 shl 16); val h = java.nio.ByteBuffer.allocate(8).putInt(b.width).putInt(b.height); z.write(h.array())
        val t = ByteArray(1 shl 16); while (buf.hasRemaining()) { val n = minOf(t.size, buf.remaining()); buf.get(t, 0, n); z.write(t, 0, n) }
        z.finish(); d.end()
    }
    fun read(i: java.io.InputStream): Bitmap {
        val z = java.io.DataInputStream(java.util.zip.InflaterInputStream(i.buffered(1 shl 16))); val w = z.readInt(); val h = z.readInt()
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16); val buf = java.nio.ByteBuffer.allocateDirect(b.rowBytes * h); val t = ByteArray(1 shl 16)
        while (buf.hasRemaining()) { val n = minOf(t.size, buf.remaining()); z.readFully(t, 0, n); buf.put(t, 0, n) }
        buf.rewind(); b.copyPixelsFromBuffer(buf); b.setHasAlpha(false); return b
    }
}

/**
 * A draft is a folder under filesDir/drafts/<id>. Since 1.5 it holds
 * draft.json (the history, the versions and where it stands), the picked file
 * and the pictures made since. Older drafts (work.png, orig.png, layers.json,
 * players.json) still open, and become the new kind when saved.
 */
object Drafts {

    data class Draft(val id: String, val dir: File, val ts: Long) {
        val isCollage: Boolean get() = File(dir, "collage.json").exists()
    }

    fun root(ctx: Context): File = File(ctx.filesDir, "drafts").apply { mkdirs() }

    fun list(ctx: Context): List<Draft> =
        (root(ctx).listFiles() ?: emptyArray())
            .filter { it.isDirectory && (File(it, "draft.json").exists() || File(it, "work.png").exists() || File(it, "collage.json").exists()) }
            .map { dir ->
                val ts = File(dir, "ts.txt").takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
                    ?: dir.lastModified()
                Draft(dir.name, dir, ts)
            }
            .sortedByDescending { it.ts }

    fun thumb(d: Draft): Bitmap? {
        val f = File(d.dir, "thumb.jpg")
        return if (f.exists()) BitmapFactory.decodeFile(f.absolutePath) else null
    }

    /** What was last written to each file, so an unchanged picture is not compressed again. */
    private val written = HashMap<String, java.lang.ref.WeakReference<Bitmap>>()

    private fun write(dir: File, name: String, b: Bitmap, touched: Int = 0) {
        val f = File(dir, name); val key = "${f.absolutePath}#$touched"
        synchronized(written) { if (f.exists() && written[key]?.get() === b) return }
        // Written beside and then swapped in: a phone that dies mid-save keeps the old draft.
        val t = File(dir, "$name.tmp")
        FileOutputStream(t).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (!t.renameTo(f)) { t.copyTo(f, true); t.delete() }
        synchronized(written) {
            written.keys.removeAll { it.startsWith(f.absolutePath + "#") }
            written[key] = java.lang.ref.WeakReference(b)
        }
    }

    fun save(ctx: Context, id: String?, work: Bitmap, orig: Bitmap, layers: List<TLayer>,
             players: List<PLayer> = emptyList(), thumb: Bitmap? = null): String {
        val useId = id ?: System.currentTimeMillis().toString()
        val dir = File(root(ctx), useId).apply { mkdirs() }
        write(dir, "work.png", work)
        write(dir, "orig.png", orig)
        // The card on the home screen shows the picture as edited, layers and all.
        val th = thumb ?: Compositor.thumb(Scene(work, players, layers), 400)
        FileOutputStream(File(dir, "thumb.jpg")).use { th.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        File(dir, "layers.json").writeText(layersToJson(layers))
        writePlayers(dir, players)
        File(dir, "ts.txt").writeText(System.currentTimeMillis().toString())
        return useId
    }

    // ---------- the draft with its history ----------

    /** A kept moment with a name. */
    class Version(val name: String, val at: Long, val state: JSONObject)

    /** Written whole beside the old one and swapped in, so a phone that dies mid-save keeps the last good draft. */
    fun save(shelf: Shelf, live: EditorState, history: History, versions: List<Version>) = synchronized(shelf) {
        val dir = shelf.dir.apply { mkdirs() }
        shelf.begin()
        val o = history.json(live, shelf); val keep = HashSet<String>()
        o.put("versions", JSONArray().also { a -> versions.forEach { v -> names(v.state, keep); a.put(JSONObject().apply { put("name", v.name); put("at", v.at); put("state", v.state) }) } })
        val st = o.getJSONArray("steps"); for (i in 0 until st.length()) names(st.getJSONObject(i).getJSONObject("state"), keep)
        o.put("v", 2)
        val t = File(dir, "draft.tmp"); t.writeText(o.toString()); if (!t.renameTo(File(dir, "draft.json"))) throw java.io.IOException("The draft could not be written")
        val th = Compositor.thumb(Scene(live.base, live.layers, live.texts), 400)
        FileOutputStream(File(dir, "thumb.jpg")).use { th.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        File(dir, "ts.txt").writeText(System.currentTimeMillis().toString())
        shelf.sweep(keep)
        // What an older version of Candor wrote has been taken over.
        dir.listFiles()?.forEach { if (it.name == "work.png" || it.name == "orig.png" || it.name == "layers.json" || it.name == "players.json" || it.name.startsWith("pl-")) it.delete() }
    }

    private fun names(s: JSONObject, into: HashSet<String>) {
        if (s.has("raw")) into.add(s.getString("raw")); val l = s.optJSONArray("layers") ?: return
        for (i in 0 until l.length()) { for (k in listOf("px", "src", "mask")) l.getJSONObject(i).optString(k).takeIf { it.isNotEmpty() }?.let { into.add(it) }
            l.getJSONObject(i).optJSONArray("pieces")?.let { a -> for (k in 0 until a.length()) a.getJSONObject(k).optString("px").takeIf { it.isNotEmpty() }?.let { into.add(it) } } }
    }

    class Opened(val state: EditorState, val first: Bitmap, val versions: List<Version>)

    /** Open either kind of draft into [history]. */
    fun open(ctx: Context, d: Draft, shelf: Shelf, history: History): Opened? {
        val f = File(d.dir, "draft.json")
        if (f.exists()) {
            val o = JSONObject(f.readText()); val s = history.load(o, shelf)
            val vs = o.optJSONArray("versions") ?: JSONArray()
            return Opened(s, first(shelf) ?: s.ground.raw, (0 until vs.length()).map { i -> vs.getJSONObject(i).let { Version(it.getString("name"), it.getLong("at"), it.getJSONObject("state")) } })
        }
        val w = loadWork(d) ?: return null; val o = loadOrig(d) ?: w
        keepFirst(shelf, o)
        return Opened(EditorState(Ground(w), loadPlayers(d, ctx), loadLayers(d), -1), o, emptyList())
    }

    private fun first(shelf: Shelf): Bitmap? = try { if (File(shelf.dir, "source").exists()) (if (shelf.rawFile() != null) RawFile.preview(File(shelf.dir, "source")) else shelf.get("source")) else File(shelf.dir, "first.png").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.absolutePath) } } catch (e: Exception) { null }

    /** For a photo that has no file of its own (an older draft, a collage): keep how it looked at the start. */
    fun keepFirst(shelf: Shelf, b: Bitmap) { val f = File(shelf.dir, "first.png"); if (!f.exists()) try { FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } catch (e: Exception) { f.delete() } }

    // ---------- which file came from which draft ----------

    /** Remember an exported file by its size and fingerprint: opened again, it can lead back to the draft. */
    fun noteExport(dir: File, bytes: Long, sha: String) { val f = File(dir, "exports.txt"); val old = if (f.exists()) f.readLines().takeLast(49) else emptyList(); f.writeText((old + "$bytes $sha").joinToString("\n")) }

    fun ofExport(ctx: Context, uri: android.net.Uri): Draft? = try {
        val all = list(ctx).filter { File(it.dir, "exports.txt").exists() }
        if (all.isEmpty()) null else {
            val md = java.security.MessageDigest.getInstance("SHA-256"); var n = 0L
            ctx.contentResolver.openInputStream(uri)?.use { i -> val b = ByteArray(1 shl 16); while (true) { val r = i.read(b); if (r < 0) break; md.update(b, 0, r); n += r } }
            val key = "$n ${md.digest().joinToString("") { "%02x".format(it) }}"; all.firstOrNull { key in File(it.dir, "exports.txt").readLines() }
        }
    } catch (e: Exception) { null }

    /** Layers: pixels as PNGs, everything else as JSON. */
    fun writePlayers(dir: File, players: List<PLayer>) {
        for (pl in players) {
            if (pl.kind == Kind.PHOTO) {
                write(dir, "pl-${pl.id}.png", pl.bitmap)
                if (pl.srcBitmap !== pl.bitmap) write(dir, "pl-${pl.id}-src.png", pl.srcBitmap) else File(dir, "pl-${pl.id}-src.png").delete()
            }
            pl.alphaMask?.let { write(dir, "pl-${pl.id}-mask.png", it, pl.maskVersion) }
        }
        File(dir, "players.json").writeText(playersToJson(players))
        // A layer deleted since the last save left its PNGs behind and the
        // draft folder only grew. Files of layers no longer present go.
        val keep = players.map { it.id.toString() }.toSet()
        dir.listFiles()?.forEach { f ->
            val m = Regex("^pl-(-?\\d+)(-src|-mask)?\\.png$").find(f.name) ?: return@forEach
            if (m.groupValues[1] !in keep) f.delete()
        }
        // A layer whose mask was cleared must not reload the old mask.
        for (pl in players) if (pl.alphaMask == null) File(dir, "pl-${pl.id}-mask.png").delete()
    }

    fun loadPlayers(d: Draft, ctx: Context? = null): MutableList<PLayer> {
        val f = File(d.dir, "players.json")
        if (!f.exists()) return mutableListOf()
        val out = mutableListOf<PLayer>()
        val arr = try { JSONArray(f.readText()) } catch (e: Exception) { return out }
        for (i in 0 until arr.length()) try {
            // One damaged layer no longer takes the others with it.
            val o = arr.getJSONObject(i)
            val id = o.getLong("id")
            fun pic(n: String): Bitmap? = File(d.dir, n).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.absolutePath) }
            player(ctx, o, { pic("pl-$id.png") }, { pic("pl-$id-src.png") }, { pic("pl-$id-mask.png") })?.let { out.add(it.pieces()) }
        } catch (e: Exception) { /* next layer */ }
        return out
    }

    /** One layer from its text and its pictures; null when its photo is gone. */
    fun player(ctx: Context?, o: JSONObject, px: () -> Bitmap?, srcPx: () -> Bitmap?, maskPx: () -> Bitmap?): PLayer? {
        val kind = Kind.of(o.optString("kind"))
        val bmp = if (kind == Kind.PHOTO) px() ?: return null else BLANK
        return PLayer(
            id = o.getLong("id"), name = o.optString("name", "Layer"),
            bitmap = bmp, srcBitmap = if (kind == Kind.PHOTO) srcPx() ?: bmp else BLANK, alphaMask = maskPx(),
            cx = o.getDouble("cx").toFloat(), cy = o.getDouble("cy").toFloat(),
            scale = o.getDouble("scale").toFloat(), rotation = o.getDouble("rotation").toFloat(),
            opacity = o.optInt("opacity", 255), visible = o.optBoolean("visible", true),
            flipH = o.optBoolean("flipH", false), feather = o.optInt("feather", 0),
            shadow = o.optInt("shadow", 0), bright = o.optInt("bright", 0),
            contrast = o.optInt("contrast", 0), sat = o.optInt("sat", 0),
            kind = kind, mode = Mode.of(o.optString("mode")), clip = o.optBoolean("clip", false),
            locked = o.optBoolean("locked", false),
            grade = o.optJSONObject("grade")?.let { Recipes.fromJson(ctx, it) } ?: if (kind == Kind.ADJUST) Grade() else null,
            lookId = o.optString("look").ifEmpty { null },
            fill = o.optJSONObject("fill")?.let { Paintwork(it.getInt("a"), it.getInt("b"), it.optInt("style"), it.optInt("angle", 90)) },
            shadowBlur = o.optInt("shBlur", 30), shadowDist = o.optInt("shDist", 20),
            outline = o.optInt("line", 0), outlineColor = o.optInt("lineC", Color.WHITE),
            lw = o.optInt("lw", bmp.width), lh = o.optInt("lh", bmp.height), group = o.optLong("group", 0L), full = o.optInt("full", 255)
        )
    }

    /** Layers that carry no photo share this one pixel. */
    val BLANK: Bitmap by lazy { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) }

    fun playersToJson(players: List<PLayer>): String {
        val arr = JSONArray()
        for (pl in players) {
            arr.put(JSONObject().apply {
                put("id", pl.id); put("name", pl.name); put("kind", pl.kind.key)
                put("cx", pl.cx.toDouble()); put("cy", pl.cy.toDouble())
                put("scale", pl.scale.toDouble()); put("rotation", pl.rotation.toDouble())
                put("opacity", pl.opacity); put("visible", pl.visible); put("flipH", pl.flipH)
                put("feather", pl.feather); put("shadow", pl.shadow)
                put("bright", pl.bright); put("contrast", pl.contrast); put("sat", pl.sat)
                put("mode", pl.mode.key); put("clip", pl.clip); put("locked", pl.locked)
                pl.grade?.let { put("grade", Recipes.toJson(it)) }
                pl.lookId?.let { put("look", it) }
                pl.fill?.let { f -> put("fill", JSONObject().apply { put("a", f.a); put("b", f.b); put("style", f.style); put("angle", f.angle) }) }
                put("shBlur", pl.shadowBlur); put("shDist", pl.shadowDist); put("line", pl.outline); put("lineC", pl.outlineColor)
                put("lw", pl.lw); if (pl.group != 0L) put("group", pl.group); if (pl.full != 255) put("full", pl.full); put("lh", pl.lh)
            })
        }
        return arr.toString()
    }

    fun loadWork(d: Draft): Bitmap? = BitmapFactory.decodeFile(File(d.dir, "work.png").absolutePath)
    fun loadOrig(d: Draft): Bitmap? = BitmapFactory.decodeFile(File(d.dir, "orig.png").absolutePath)

    fun loadLayers(d: Draft): MutableList<TLayer> {
        val f = File(d.dir, "layers.json")
        if (!f.exists()) return mutableListOf()
        return try { jsonToLayers(f.readText()) } catch (e: Exception) { mutableListOf() }
    }

    fun delete(d: Draft) { d.dir.deleteRecursively() }

    fun layersToJson(layers: List<TLayer>): String {
        val arr = JSONArray()
        for (l in layers) {
            arr.put(JSONObject().apply {
                put("text", l.text); put("nx", l.nx.toDouble()); put("ny", l.ny.toDouble())
                put("size", l.sizeFrac.toDouble()); put("color", l.color)
                put("font", l.font); put("rot", l.rotation.toDouble()); put("op", l.opacity); put("line", l.outline); put("shadow", l.shadow); put("plate", l.plate)
            })
        }
        return arr.toString()
    }

    fun jsonToLayers(s: String): MutableList<TLayer> {
        val arr = JSONArray(s)
        val out = mutableListOf<TLayer>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(TLayer(
                o.getString("text"),
                o.getDouble("nx").toFloat(), o.getDouble("ny").toFloat(),
                o.getDouble("size").toFloat(),
                if (o.has("color")) o.getInt("color") else Color.WHITE,
                o.optInt("font", 0), o.optDouble("rot", 0.0).toFloat(), o.optInt("op", 255), o.optInt("line", 0), o.optBoolean("shadow", true), o.optInt("plate", 0)
            ))
        }
        return out
    }
}
