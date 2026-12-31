package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.Mode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** A draft is a folder under filesDir/drafts/<id>: work.png, orig.png,
 *  layers.json, thumb.jpg, ts.txt. Drafts survive the app being closed. */
object Drafts {

    data class Draft(val id: String, val dir: File, val ts: Long) {
        val isCollage: Boolean get() = File(dir, "collage.json").exists()
    }

    fun root(ctx: Context): File = File(ctx.filesDir, "drafts").apply { mkdirs() }

    fun list(ctx: Context): List<Draft> =
        (root(ctx).listFiles() ?: emptyArray())
            .filter { it.isDirectory && (File(it, "work.png").exists() || File(it, "collage.json").exists()) }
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
            val kind = Kind.of(o.optString("kind"))
            val bmp = if (kind == Kind.PHOTO) BitmapFactory.decodeFile(File(d.dir, "pl-$id.png").absolutePath) ?: continue else BLANK
            val src = if (kind == Kind.PHOTO) BitmapFactory.decodeFile(File(d.dir, "pl-$id-src.png").absolutePath) ?: bmp else BLANK
            val maskF = File(d.dir, "pl-$id-mask.png")
            val mask = if (maskF.exists()) BitmapFactory.decodeFile(maskF.absolutePath) else null
            out.add(PLayer(
                id = id, name = o.optString("name", "Layer"),
                bitmap = bmp, srcBitmap = src, alphaMask = mask,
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
                lw = o.optInt("lw", bmp.width), lh = o.optInt("lh", bmp.height)
            ))
        } catch (e: Exception) { /* next layer */ }
        return out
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
                put("lw", pl.lw); put("lh", pl.lh)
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
