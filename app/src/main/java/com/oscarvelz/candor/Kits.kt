package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.oscarvelz.candor.engine.By
import com.oscarvelz.candor.engine.Grade
import com.oscarvelz.candor.engine.Guide
import com.oscarvelz.candor.engine.Join
import com.oscarvelz.candor.engine.Look
import com.oscarvelz.candor.engine.MaskSet
import com.oscarvelz.candor.engine.Mode
import com.oscarvelz.candor.engine.P
import com.oscarvelz.candor.engine.Part
import com.oscarvelz.candor.engine.Share
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.max

/**
 * A whole edit as settings alone: every adjustment, look and mask, without
 * a single pixel of the photo it came from. What a mask found in that photo
 * is found again in the next one.
 */
object Kits {
    /** What of these layers can travel: adjustments over the whole picture, looks, and masks. */
    fun portable(l: List<PLayer>): List<PLayer> = l.filter { it.kind == Kind.ADJUST && it.visible && !it.clip && it.opacity > 0 && it.grade?.isNeutral == false }

    fun of(layers: List<PLayer>, groups: Set<Share>, masks: Boolean): JSONArray = JSONArray().also { a ->
        for (l in portable(layers)) { if (l.mask != null && !masks) continue; val g = if (l.mask != null) l.grade!! else l.grade!!.only(groups); if (g.isNeutral) continue
            a.put(JSONObject().apply { put("name", l.name); put("op", l.opacity); put("mode", l.mode.key); put("grade", Recipes.toJson(g)); l.lookId?.let { put("look", it) }
                l.mask?.let { m -> put("inv", m.invert); put("pieces", JSONArray().also { b -> for (q in m.parts) b.put(JSONObject().apply { put("by", q.by.name); put("join", q.join.name); put("inv", q.invert); put("p", JSONArray().also { p -> q.p.forEach { p.put(it.toDouble()) } }) }) }) } }) } }

    private fun parts(o: JSONObject): List<Part>? = o.optJSONArray("pieces")?.let { a -> List(a.length()) { i -> val q = a.getJSONObject(i); val p = q.getJSONArray("p"); Part(By.valueOf(q.getString("by")), Join.valueOf(q.getString("join")), q.getBoolean("inv"), FloatArray(p.length()) { p.getDouble(it).toFloat() }) } }

    /** True when laying this kit on a photo has to look for a subject or a sky. */
    fun looks(kit: JSONArray): Boolean = (0 until kit.length()).any { i -> parts(kit.getJSONObject(i))?.any { it.by.reads && it.by != By.OBJECT } == true }

    class Laid(val layers: List<PLayer>, /** Plain sentences on what could not come along. */ val left: List<String>)

    /**
     * The kit's layers for photo [b]. Painted strokes and tapped objects belong
     * to the photo they were made on: a mask that starts with one stays behind.
     * Without [find], masks that would need looking are left out too (small previews).
     */
    fun lay(ctx: Context, kit: JSONArray, b: Bitmap, id: String?, find: Boolean = true): Laid {
        val out = ArrayList<PLayer>(); val left = ArrayList<String>(); var cut: Bitmap? = null; var sky: Bitmap? = null; var relief: com.oscarvelz.candor.engine.Relief? = null; var n = System.nanoTime()
        for (i in 0 until kit.length()) { val o = kit.getJSONObject(i); val name = o.getString("name"); var set: MaskSet? = null
            val ps = parts(o)
            if (ps != null) { val keep = ArrayList<Part>(); var gone = false
                for ((k, q) in ps.withIndex()) { val plate = when { q.by == By.LAMP || q.by == By.DISTANCE -> { if (!find || !Pack.has(ctx, Pack.DEPTH)) { if (k == 0) gone = true; continue }; if (q.by == By.LAMP) (relief ?: Ai.relief(ctx, b).also { relief = it }).plate(q.p) else Ai.distance(ctx, b) }
                        !q.by.painted -> null
                        q.by == By.BRUSH || q.by == By.OBJECT || !find -> { if (k == 0) gone = true; continue }
                        q.by == By.SKY -> { if (!Pack.has(ctx, Pack.DEPTH)) { if (k == 0) gone = true; continue }; PLayer.plateOf(sky ?: Ai.sky(ctx, b).also { sky = it }) }
                        else -> { if (!Pack.has(ctx, Pack.ISNET) && !Pack.has(ctx, Pack.BIREF)) { if (k == 0) gone = true; continue }; val c = cut ?: Ai.cutoutGeneral(ctx, b).also { cut = it }; PLayer.plateOf(if (q.by == By.BACKGROUND) inverted(c) else c) } }
                    if (k == 0 && plate?.isEmpty == true) { gone = true; if (find) left.add("$name: nothing like it in this photo"); break }
                    keep.add(q.with(plate = plate)) }
                if (gone) { if (find && left.none { it.startsWith("$name:") }) left.add(if (ps[0].by == By.BRUSH || ps[0].by == By.OBJECT) "$name: painted or picked by hand on the other photo" else "$name: needs the AI pack, on the home screen"); continue }
                set = MaskSet(keep, o.optBoolean("inv")) }
            out.add(PLayer(n++, name, Drafts.BLANK, Drafts.BLANK, null, b.width / 2f, b.height / 2f, 1f, 0f, opacity = o.getInt("op"), kind = Kind.ADJUST, mode = Mode.of(o.optString("mode")), grade = Recipes.fromJson(ctx, o.getJSONObject("grade")), lookId = id ?: o.optString("look").ifEmpty { null }, lw = b.width, lh = b.height).apply { mask = set; full = o.getInt("op") }) }
        return Laid(out, left)
    }

    /** Paste over [now]: the unmasked adjustments and looks are replaced, photos and the person's own masks stay. */
    fun over(now: List<PLayer>, laid: List<PLayer>): List<PLayer> { val rest = now.filterNot { it.kind == Kind.ADJUST && it.mask == null && !it.clip && !it.locked }
        val names = rest.map { it.name }; val fresh = laid.filterNot { l -> l.mask != null && rest.any { it.name == l.name && it.mask?.parts?.size == l.mask!!.parts.size && it.grade == l.grade && names.contains(l.name) } }; return rest + fresh }

    fun inverted(m: Bitmap): Bitmap { val o = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888); Canvas(o).drawBitmap(m, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f))) }); return o }

    // ---------- copied settings, kept until the next copy ----------

    private fun held(ctx: Context) = File(ctx.filesDir, "copied.json")
    fun copy(ctx: Context, kit: JSONArray) = held(ctx).writeText(kit.toString())
    fun copied(ctx: Context): JSONArray? = try { JSONArray(held(ctx).readText()).takeIf { it.length() > 0 } } catch (e: Exception) { null }

    // ---------- files ----------

    /** Looks as one text file for another phone. Imported tables go inside it. */
    fun export(ctx: Context, l: List<Look>): String = JSONObject().apply { put("candor", 1); val tables = JSONObject()
        fun table(g: JSONObject) { val id = g.optString("cube"); if (id.isNotEmpty() && !tables.has(id)) Cubes.text(ctx, id)?.let { tables.put(id, it) } }
        put("looks", JSONArray().also { a -> for (x in l) a.put(JSONObject().apply { put("name", x.name); put("group", x.family); val k = x.kit
            if (k != null) { val j = JSONArray(k); for (i in 0 until j.length()) table(j.getJSONObject(i).getJSONObject("grade")); put("kit", j) } else { val g = Recipes.toJson(x.grade); table(g); put("grade", g) } }) }); put("tables", tables) }.toString()

    /** Reads such a file. Throws a plain sentence when it is something else. */
    fun import(ctx: Context, text: String): List<Look> {
        val o = try { JSONObject(text) } catch (e: Exception) { throw IllegalArgumentException("That file holds no Candor looks") }; require(o.optInt("candor") in 1..1) { "That file was made by a newer Candor" }
        val names = HashMap<String, String>(); val t = o.optJSONObject("tables") ?: JSONObject(); for (k in t.keys()) names[k] = Cubes.keep(ctx, k.substringAfter('-').removeSuffix(".cube"), t.getString(k)).id
        fun table(g: JSONObject) = g.apply { val id = optString("cube"); if (id.isNotEmpty()) { val n = names[id]; if (n == null) remove("cube") else put("cube", n) } }
        val a = o.getJSONArray("looks"); val out = ArrayList<Look>()
        for (i in 0 until minOf(a.length(), 500)) { val x = a.getJSONObject(i); val name = x.getString("name").take(60); val group = x.optString("group", "Mine").take(30).ifBlank { "Mine" }; val k = x.optJSONArray("kit")
            if (k != null) for (j in 0 until k.length()) { val z = k.getJSONObject(j); z.getString("name"); z.getInt("op"); table(z.getJSONObject("grade")); parts(z) }
            out.add(Look("", name, group, if (k != null) Grade() else Recipes.fromJson(ctx, table(x.getJSONObject("grade"))), k?.toString())) }
        return out
    }

    class FromXmp(val name: String, val grade: Grade, /** What the preset asks for that Candor does not do. */ val left: List<String>)

    /**
     * A develop preset in Adobe's XMP or older lrtemplate text. Each setting goes
     * to the slider of the same purpose, so the result is near, never the same:
     * the two programs work light and color out in different ways.
     */
    fun xmp(text: String, fallback: String): FromXmp {
        fun s(k: String): String? = Regex("(?:crs:|\\b)" + k + "\\s*=\\s*[\"']?([^\"',>}\\n]+)").find(text)?.groupValues?.get(1)?.trim() ?: Regex("<crs:$k>\\s*([^<]+?)\\s*</crs:$k>").find(text)?.groupValues?.get(1)
        fun n(vararg k: String): Float { for (x in k) s(x)?.removePrefix("+")?.toFloatOrNull()?.let { return it }; return 0f }
        val g = Grade(); fun put(p: P, v: Float) { g[p] = v.coerceIn(p.min.toFloat(), p.max.toFloat()) }
        put(P.EXPOSURE, n("Exposure2012", "Exposure") / 2.2f * 100f); put(P.CONTRAST, n("Contrast2012")); put(P.HIGHLIGHTS, n("Highlights2012")); put(P.SHADOWS, n("Shadows2012")); put(P.WHITES, n("Whites2012")); put(P.BLACKS, n("Blacks2012"))
        put(P.TEMP, n("IncrementalTemperature")); put(P.TINT, n("IncrementalTint")); put(P.VIBRANCE, n("Vibrance")); put(P.SATURATION, n("Saturation"))
        put(P.TEXTURE, n("Texture")); put(P.CLARITY, n("Clarity2012")); put(P.DEHAZE, n("Dehaze")); put(P.SHARPEN, n("Sharpness") / 1.5f); if (s("SharpenRadius") != null) put(P.SHARP_RADIUS, n("SharpenRadius") * 10); put(P.SHARP_EDGES, n("SharpenEdgeMasking")); put(P.DENOISE, n("LuminanceSmoothing"))
        put(P.VIGNETTE, n("PostCropVignetteAmount")); if (g[P.VIGNETTE] != 0f) { if (s("PostCropVignetteMidpoint") != null) put(P.VIG_MID, n("PostCropVignetteMidpoint")); if (s("PostCropVignetteFeather") != null) put(P.VIG_SOFT, n("PostCropVignetteFeather")); put(P.VIG_ROUND, n("PostCropVignetteRoundness")) }
        put(P.GRAIN, n("GrainAmount")); if (g[P.GRAIN] > 0f) { if (s("GrainSize") != null) put(P.GRAIN_SIZE, n("GrainSize")); if (s("GrainFrequency") != null) put(P.GRAIN_ROUGH, n("GrainFrequency")) }
        val gray = s("ConvertToGrayscale").equals("true", true) || s("Treatment").equals("Black & White", true) || s("Treatment").equals("Black &amp; White", true); if (gray) g[P.MONO] = 100f
        listOf("Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Magenta").forEachIndexed { i, c -> g.mix[i * 3] = n("HueAdjustment$c").coerceIn(-100f, 100f); g.mix[i * 3 + 1] = n("SaturationAdjustment$c").coerceIn(-100f, 100f); g.mix[i * 3 + 2] = (if (gray) n("GrayMixer$c") else n("LuminanceAdjustment$c")).coerceIn(-100f, 100f) }
        // Their hue circle is the screen's, Candor's is the eye's: the same color stands at another angle.
        fun hue(h: Float): Float { val c = Color.HSVToColor(floatArrayOf(((h % 360) + 360) % 360, 0.6f, 0.8f)); val o = FloatArray(3); Guide.lab(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f, o); return ((Math.toDegrees(kotlin.math.atan2(o[2], o[1]).toDouble()) + 360) % 360).toFloat() }
        fun tone(h: P, c: P, l: P, hk: String, sk: String, lk: String) { val v = n(sk); if (v > 0f) { put(h, hue(n(hk))); put(c, v) }; put(l, n(lk)) }
        tone(P.SH_HUE, P.SH_SAT, P.SH_LUM, "SplitToningShadowHue", "SplitToningShadowSaturation", "ColorGradeShadowLum"); tone(P.HI_HUE, P.HI_SAT, P.HI_LUM, "SplitToningHighlightHue", "SplitToningHighlightSaturation", "ColorGradeHighlightLum")
        tone(P.MID_HUE, P.MID_SAT, P.MID_LUM, "ColorGradeMidtoneHue", "ColorGradeMidtoneSat", "ColorGradeMidtoneLum"); tone(P.ALL_HUE, P.ALL_SAT, P.ALL_LUM, "ColorGradeGlobalHue", "ColorGradeGlobalSat", "ColorGradeGlobalLum"); put(P.BALANCE, n("SplitToningBalance")); if (s("ColorGradeBlending") != null) put(P.BLENDING, n("ColorGradeBlending"))
        listOf("", "Red", "Green", "Blue").forEachIndexed { i, c -> val body = Regex("<crs:ToneCurvePV2012$c>(.*?)</crs:ToneCurvePV2012$c>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1) ?: Regex("\\bToneCurvePV2012$c\\s*=\\s*\\{([^}]*)\\}").find(text)?.groupValues?.get(1)
            if (body != null) { val v = Regex("\\d+(?:\\.\\d+)?").findAll(body.replace(Regex("<[^>]*>"), " ")).map { it.value.toFloat() / 255f }.toList(); val p = (0 until v.size / 2).map { Grade.Pt(v[it * 2].coerceIn(0f, 1f), v[it * 2 + 1].coerceIn(0f, 1f)) }.distinctBy { it.x }.sortedBy { it.x }
                if (p.size in 2..32 && p != Grade.IDENTITY) g.curves[i] = p } }
        val left = ArrayList<String>(); if (listOf("ParametricShadows", "ParametricDarks", "ParametricLights", "ParametricHighlights").any { n(it) != 0f }) left.add("region curve")
        if (Regex("crs:Look>|CameraProfile\\s*=|crs:Look\\b").containsMatchIn(text)) left.add("profile"); if (Regex("MaskGroupBasedCorrections|GradientBasedCorrections|PaintBasedCorrections|CircularGradientBasedCorrections").containsMatchIn(text)) left.add("masks")
        if (s("LensProfileEnable") == "1") left.add("lens correction"); if (s("PerspectiveUpright")?.let { it != "0" } == true) left.add("perspective"); if (Regex("(?:crs:|\\b)(?:Temperature|Tint)\\s*=").containsMatchIn(text) && s("WhiteBalance") !in listOf(null, "As Shot")) left.add("fixed white balance"); if (listOf("RedHue", "RedSaturation", "GreenHue", "GreenSaturation", "BlueHue", "BlueSaturation").any { n(it) != 0f }) left.add("calibration")
        val name = Regex("<crs:Name>.*?<rdf:li[^>]*>([^<]+)</rdf:li>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1) ?: Regex("\\btitle\\s*=\\s*\"([^\"]+)\"").find(text)?.groupValues?.get(1) ?: fallback
        return FromXmp(name.replace("&amp;", "&").trim().take(60), g, left)
    }
}
