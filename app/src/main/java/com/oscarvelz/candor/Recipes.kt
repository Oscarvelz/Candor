package com.oscarvelz.candor

import android.content.Context
import android.net.Uri
import com.oscarvelz.candor.engine.CubeLut
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.Look
import com.oscarvelz.candor.engine.Looks
import com.oscarvelz.candor.engine.P
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Recipes as text: inside drafts, and as the person's own saved looks. */
object Recipes {

    fun toJson(g: Grade): JSONObject = JSONObject().apply {
        for (p in P.values()) if (g[p] != p.def) put(p.key, g[p].toDouble())
        if (g.hasMix) put("mix", JSONArray().also { a -> g.mix.forEach { a.put(it.toDouble()) } })
        if (g.hasCurves) put("curves", JSONArray().also { a -> g.curves.forEach { c ->
            a.put(JSONArray().also { b -> c.forEach { pt -> b.put(pt.x.toDouble()); b.put(pt.y.toDouble()) } }) } })
        if (g.spots.isNotEmpty()) put("spots", JSONArray().also { a -> g.spots.forEach { s -> a.put(JSONArray().also { b -> for (x in floatArrayOf(s.l, s.c, s.h, s.reach, s.hue, s.sat, s.lum)) b.put(x.toDouble()) }) } })
        g.cube?.let { put("cube", it.id) }
    }

    fun fromJson(ctx: Context?, o: JSONObject): Grade = Grade().apply {
        for (p in P.values()) if (o.has(p.key)) this[p] = o.getDouble(p.key).toFloat().coerceIn(p.min.toFloat(), p.max.toFloat())
        o.optJSONArray("mix")?.let { a -> for (i in 0 until minOf(24, a.length())) mix[i] = a.getDouble(i).toFloat() }
        o.optJSONArray("curves")?.let { a ->
            for (i in 0 until minOf(4, a.length())) { val b = a.getJSONArray(i)
                if (b.length() >= 4) curves[i] = (0 until b.length() / 2).map { Grade.Pt(b.getDouble(it * 2).toFloat(), b.getDouble(it * 2 + 1).toFloat()) } }
        }
        o.optJSONArray("spots")?.let { a -> spots = (0 until minOf(8, a.length())).map { i -> val b = a.getJSONArray(i); val x = { j: Int -> b.getDouble(j).toFloat() }; Grade.Spot(x(0), x(1), x(2), x(3).coerceIn(0f, 100f), x(4).coerceIn(-100f, 100f), x(5).coerceIn(-100f, 100f), x(6).coerceIn(-100f, 100f)) } }
        val id = o.optString("cube")
        if (id.isNotEmpty() && ctx != null) cube = Cubes.load(ctx, id)
    }

    // ---------- the person's own looks ----------

    private fun file(ctx: Context) = File(ctx.filesDir, "my-looks.json")

    fun mine(ctx: Context): List<Look> = try {
        val a = JSONArray(file(ctx).readText())
        (0 until a.length()).map { i -> val o = a.getJSONObject(i); Look(o.getString("id"), o.getString("name"), o.optString("group", "Mine"), fromJson(ctx, o.getJSONObject("grade")), o.optString("kit").ifEmpty { null }) }
    } catch (e: Exception) { emptyList() }

    private fun write(ctx: Context, l: List<Look>) {
        val a = JSONArray()
        for (x in l) a.put(JSONObject().apply { put("id", x.id); put("name", x.name); put("group", x.family); x.kit?.let { put("kit", it) }; put("grade", toJson(x.grade)) })
        val t = File(ctx.filesDir, "my-looks.tmp"); t.writeText(a.toString())
        if (!t.renameTo(file(ctx))) { file(ctx).writeText(a.toString()); t.delete() }
    }

    fun keep(ctx: Context, name: String, g: Grade, group: String = "Mine", kit: String? = null): Look = keep(ctx, listOf(Look("", name, group, g.copy(), kit))).first()
    fun keep(ctx: Context, l: List<Look>): List<Look> { val t = System.currentTimeMillis(); val n = l.mapIndexed { i, x -> Look("my-$t-$i", x.name, x.family, x.grade, x.kit) }; write(ctx, mine(ctx) + n); return n }
    /** The same look, changed: photos that use it keep what they have. */
    fun change(ctx: Context, id: String, how: (Look) -> Look) = write(ctx, mine(ctx).map { if (it.id == id) how(it) else it })

    fun forget(ctx: Context, id: String) = write(ctx, mine(ctx).filter { it.id != id })

    fun all(ctx: Context): List<Look> = mine(ctx) + Looks.all
    fun byId(ctx: Context, id: String?): Look? = Looks.byId(id) ?: mine(ctx).firstOrNull { it.id == id }
}

/** Imported .cube tables, copied into the app so a draft never depends on the original file. */
object Cubes {
    private val loaded = HashMap<String, CubeLut>()
    private fun dir(ctx: Context) = File(ctx.filesDir, "cubes").apply { mkdirs() }

    fun load(ctx: Context, id: String): CubeLut? = synchronized(loaded) {
        loaded[id]?.let { return it }
        val f = File(dir(ctx), id)
        if (!f.exists() || f.parentFile != dir(ctx)) return null
        try { CubeLut.parse(id.substringAfter('-').removeSuffix(".cube"), f.readText(), id).also { loaded[id] = it } } catch (e: Exception) { null }
    }

    /** Throws with a plain sentence when the file cannot be used. */
    fun import(ctx: Context, uri: Uri, shownName: String): CubeLut {
        val text = ctx.contentResolver.openInputStream(uri)?.use { s ->
            val b = ByteArray(12_000_000); var n = 0
            while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }
            require(n < b.size) { "That file is too large to be a colour table" }
            String(b, 0, n)
        } ?: throw IllegalArgumentException("The file could not be opened")
        return keep(ctx, shownName, text)
    }

    fun text(ctx: Context, id: String): String? = File(dir(ctx), id).takeIf { it.parentFile == dir(ctx) && it.exists() }?.readText()

    fun keep(ctx: Context, shownName: String, text: String): CubeLut {
        val clean = shownName.removeSuffix(".cube").replace(Regex("[^A-Za-z0-9 _.()]"), " ").trim().take(40).ifEmpty { "Table" }
        val id = "${System.nanoTime()}-$clean.cube"
        val c = CubeLut.parse(clean, text, id)
        File(dir(ctx), id).writeText(text)
        synchronized(loaded) { loaded[id] = c }
        return c
    }
}
