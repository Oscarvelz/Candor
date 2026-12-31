package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** A draft is a folder under filesDir/drafts/<id>: work.png, orig.png,
 *  layers.json, thumb.jpg, ts.txt. Drafts survive the app being closed. */
object Drafts {

    data class Draft(val id: String, val dir: File, val ts: Long)

    fun root(ctx: Context): File = File(ctx.filesDir, "drafts").apply { mkdirs() }

    fun list(ctx: Context): List<Draft> =
        (root(ctx).listFiles() ?: emptyArray())
            .filter { it.isDirectory && File(it, "work.png").exists() }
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

    fun save(ctx: Context, id: String?, work: Bitmap, orig: Bitmap, layers: List<TLayer>,
             players: List<PLayer> = emptyList()): String {
        val useId = id ?: System.currentTimeMillis().toString()
        val dir = File(root(ctx), useId).apply { mkdirs() }
        fun write(name: String, b: Bitmap, fmt: Bitmap.CompressFormat, q: Int) {
            FileOutputStream(File(dir, name)).use { b.compress(fmt, q, it) }
        }
        write("work.png", work, Bitmap.CompressFormat.PNG, 100)
        write("orig.png", orig, Bitmap.CompressFormat.PNG, 100)
        write("thumb.jpg", Imaging.scaled(work, 400), Bitmap.CompressFormat.JPEG, 80)
        File(dir, "layers.json").writeText(layersToJson(layers))
        writePlayers(dir, players)
        File(dir, "ts.txt").writeText(System.currentTimeMillis().toString())
        return useId
    }

    /** Photo layers: pixels as PNGs, transforms and settings as JSON. */
    fun writePlayers(dir: File, players: List<PLayer>) {
        fun write(name: String, b: Bitmap) {
            FileOutputStream(File(dir, name)).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        for (pl in players) {
            write("pl-${pl.id}.png", pl.bitmap)
            write("pl-${pl.id}-src.png", pl.srcBitmap)
            pl.alphaMask?.let { write("pl-${pl.id}-mask.png", it) }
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

    /** A full editor state (base + text layers + photo layers) in one
     *  folder, in the same layout loadWork/loadLayers/loadPlayers read.
     *  The undo history stores its steps this way. */
    fun saveInto(dir: File, work: Bitmap, layers: List<TLayer>, players: List<PLayer>) {
        dir.mkdirs()
        FileOutputStream(File(dir, "work.png")).use { work.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "layers.json").writeText(layersToJson(layers))
        writePlayers(dir, players)
    }

    fun loadPlayers(d: Draft): MutableList<PLayer> {
        val f = File(d.dir, "players.json")
        if (!f.exists()) return mutableListOf()
        return try {
            val arr = JSONArray(f.readText())
            val out = mutableListOf<PLayer>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.getLong("id")
                val bmp = BitmapFactory.decodeFile(File(d.dir, "pl-$id.png").absolutePath) ?: continue
                val src = BitmapFactory.decodeFile(File(d.dir, "pl-$id-src.png").absolutePath) ?: bmp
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
                    contrast = o.optInt("contrast", 0), sat = o.optInt("sat", 0)
                ))
            }
            out
        } catch (e: Exception) { mutableListOf() }
    }

    fun playersToJson(players: List<PLayer>): String {
        val arr = JSONArray()
        for (pl in players) {
            arr.put(JSONObject().apply {
                put("id", pl.id); put("name", pl.name)
                put("cx", pl.cx.toDouble()); put("cy", pl.cy.toDouble())
                put("scale", pl.scale.toDouble()); put("rotation", pl.rotation.toDouble())
                put("opacity", pl.opacity); put("visible", pl.visible); put("flipH", pl.flipH)
                put("feather", pl.feather); put("shadow", pl.shadow)
                put("bright", pl.bright); put("contrast", pl.contrast); put("sat", pl.sat)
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
                if (o.has("color")) o.getInt("color") else Color.WHITE
            ))
        }
        return out
    }
}
