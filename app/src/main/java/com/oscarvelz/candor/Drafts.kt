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

    fun save(ctx: Context, id: String?, work: Bitmap, orig: Bitmap, layers: List<TLayer>): String {
        val useId = id ?: System.currentTimeMillis().toString()
        val dir = File(root(ctx), useId).apply { mkdirs() }
        fun write(name: String, b: Bitmap, fmt: Bitmap.CompressFormat, q: Int) {
            FileOutputStream(File(dir, name)).use { b.compress(fmt, q, it) }
        }
        write("work.png", work, Bitmap.CompressFormat.PNG, 100)
        write("orig.png", orig, Bitmap.CompressFormat.PNG, 100)
        write("thumb.jpg", Imaging.scaled(work, 400), Bitmap.CompressFormat.JPEG, 80)
        File(dir, "layers.json").writeText(layersToJson(layers))
        File(dir, "ts.txt").writeText(System.currentTimeMillis().toString())
        return useId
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
