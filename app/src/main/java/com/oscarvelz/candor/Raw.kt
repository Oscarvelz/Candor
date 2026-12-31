package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** How a RAW photo is developed: numbers beside the untouched file, to be changed at any time. */
data class RawDev(val ev: Float = 0f, val kelvin: Int = 0, val tint: Int = 0, val recover: Int = 100, val calm: Int = 0,
                  /** Tone curve and color strength it started from: the camera's own look. */
                  val curve: List<Float> = emptyList()) {
    /** 0 kelvin means the balance the camera chose. */
    val asShot: Boolean get() = kelvin == 0
    fun json() = JSONObject().apply { put("ev", ev.toDouble()); put("k", kelvin); put("t", tint); put("rec", recover); put("calm", calm); put("curve", JSONArray().also { a -> curve.forEach { a.put(it.toDouble()) } }) }
    companion object { fun of(o: JSONObject): RawDev { val c = o.getJSONArray("curve"); return RawDev(o.getDouble("ev").toFloat(), o.getInt("k"), o.getInt("t"), o.getInt("rec"), o.getInt("calm"), List(c.length()) { c.getDouble(it).toFloat() }) } }
}

/** RAW files, read by LibRaw and developed by Candor's own code in floating point (cpp/rawcore.h). */
object Raw {
    private val ready: Boolean by lazy { try { System.loadLibrary("candorraw"); true } catch (e: Throwable) { false } }

    @JvmStatic external fun open(path: String): Long
    @JvmStatic external fun close(h: Long)
    @JvmStatic external fun info(h: Long): FloatArray
    @JvmStatic external fun model(h: Long): String
    @JvmStatic external fun turned(h: Long): Int
    @JvmStatic external fun thumb(h: Long): ByteArray?
    @JvmStatic external fun read(h: Long, small: Boolean, room: String?): Boolean
    @JvmStatic external fun start(h: Long, jpeg: IntArray?, w: Int, hh: Int): FloatArray
    @JvmStatic external fun balance(h: Long, kelvin: Float, tint: Float): FloatArray
    @JvmStatic external fun develop(h: Long, how: FloatArray, into: Bitmap)

    /** Ordinary pictures say so in their first bytes; only what is left is worth trying as RAW. */
    fun maybe(ctx: Context, uri: Uri): Boolean = try {
        val b = ByteArray(16); val n = ctx.contentResolver.openInputStream(uri)?.use { it.read(b) } ?: 0; fun at(i: Int) = b[i].toInt() and 255
        val s = String(b, Charsets.ISO_8859_1)
        n >= 12 && !(at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF) && !s.startsWith("\u0089PNG") && !s.startsWith("GIF8") && !s.startsWith("RIFF") && !s.startsWith("BM") && !(s.substring(4, 8) == "ftyp" && s.substring(8, 11) != "crx") && ready
    } catch (e: Exception) { false }

    fun isRaw(ctx: Context, uri: Uri): Boolean = maybe(ctx, uri) && try { file(ctx, uri) { f -> val h = open(f.path); if (h != 0L) close(h); h != 0L } } catch (e: Exception) { false }

    /** LibRaw wants a real file. */
    private fun <T> file(ctx: Context, uri: Uri, use: (File) -> T): T {
        if (uri.scheme == "file") return use(File(uri.path!!))
        val t = File(ctx.cacheDir, "in-${System.nanoTime()}.raw")
        try { ctx.contentResolver.openInputStream(uri)!!.use { i -> t.outputStream().use { i.copyTo(it, 1 shl 16) } }; return use(t) } finally { t.delete() }
    }

    /** One photo out of its RAW file with the camera's look, for the places that only want a picture. */
    fun picture(ctx: Context, uri: Uri, side: Int = 0): Bitmap? = file(ctx, uri) { f ->
        // A small picture: the camera's own JPEG is there already.
        if (side in 1..2400) RawFile.preview(f)?.let { b -> if (maxOf(b.width, b.height) >= side) { val k = side / maxOf(b.width, b.height).toFloat(); return@file Imaging.copy(Frames.sized(b, maxOf(1, Math.round(b.width * k)), maxOf(1, Math.round(b.height * k)))) } }
        RawFile(ctx, f).use { r -> val b = r.develop(r.start()); if (side > 0 && maxOf(b.width, b.height) > side) { val k = side / maxOf(b.width, b.height).toFloat(); Frames.sized(b, Math.round(b.width * k), Math.round(b.height * k)) } else b }
    }
}

/**
 * An open RAW file. Its colors are worked out once at full size and once
 * small; every change of the settings after that only runs them through
 * white balance, highlights and tone again.
 */
class RawFile(private val ctx: Context, private val file: File) : java.io.Closeable {
    val width: Int; val height: Int; val iso: Int; val model: String
    /** The camera's own white balance, as kelvin and tint. */
    val kelvin: Int; val tint: Int; val bits: Int; val packing: Int
    /** True when this phone's memory only allows half the width and height. */
    val halved: Boolean
    private val shot: FloatArray
    private var full = 0L; private var small = 0L

    init {
        val h = Raw.open(file.path); if (h == 0L) throw IOException("This RAW file could not be read")
        val i = Raw.info(h); model = Raw.model(h); iso = i[2].toInt(); shot = floatArrayOf(i[3], i[4], i[5]); kelvin = Math.round(i[6] / 50) * 50; tint = i[7].toInt(); bits = i[8].toInt(); packing = i[9].toInt(); Raw.close(h)
        // Eight bytes a pixel for the picture, and as much again while it is worked on.
        val m = android.app.ActivityManager.MemoryInfo(); (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(m)
        halved = i[0].toLong() * i[1].toLong() > maxOf(12_600_000L, m.totalMem / 215)
        width = if (halved) i[0].toInt() / 2 else i[0].toInt(); height = if (halved) i[1].toInt() / 2 else i[1].toInt()
    }

    private fun handle(little: Boolean): Long = synchronized(this) {
        val have = if (little) small else full; if (have != 0L) return have
        val h = Raw.open(file.path); if (h == 0L) throw IOException("This RAW file could not be read")
        try { Raw.read(h, little || halved, if (little) null else File(ctx.cacheDir, "raw-${System.nanoTime()}.rgb").path) } catch (e: Throwable) { Raw.close(h); throw e }
        if (little) small = h else full = h; h
    }

    /** Where a first look at this photo starts: as close to the camera's own picture as its light allows. */
    fun start(): RawDev { val h = handle(true)
        val j = preview(file, 900, turn = false); val c = if (j != null) { val p = IntArray(j.width * j.height); j.getPixels(p, 0, j.width, 0, 0, j.width, j.height); Raw.start(h, p, j.width, j.height) } else Raw.start(h, null, 0, 0)
        // Color noise shows from ISO 800 on; a little of it is always taken out there, and the slider shows how much.
        return RawDev(calm = if (iso < 800) 0 else (12 * (Math.log(iso / 400.0) / Math.log(2.0))).toInt().coerceIn(0, 60), curve = c.toList()) }

    private fun numbers(d: RawDev): FloatArray { val m = if (d.asShot) shot else Raw.balance(handle(true), d.kelvin.toFloat(), d.tint.toFloat())
        return floatArrayOf(d.ev, m[0], m[1], m[2], d.curve[65], d.recover / 100f, d.calm / 100f) + d.curve.subList(0, 65).toFloatArray() }

    fun develop(d: RawDev): Bitmap { val b = Bitmap.createBitmap(width, height, Bitmap.Config.RGBA_F16); Raw.develop(handle(false), numbers(d), b); b.setHasAlpha(false); return b }

    /** The same at half the size or less, quick enough to follow a slider. */
    fun quick(d: RawDev, side: Int = 1400): Bitmap { val h = handle(true)
        val w = (if (halved) width else width / 2); val hh = (if (halved) height else height / 2)
        val b = Bitmap.createBitmap(w, hh, Bitmap.Config.RGBA_F16); Raw.develop(h, numbers(d.copy(calm = 0)), b); b.setHasAlpha(false); return if (maxOf(w, hh) > side) Mips.fit(b, side) else b }

    /** Give the large memory back; it is worked out again when next asked for. */
    fun rest() = synchronized(this) { if (full != 0L) { Raw.close(full); full = 0 } }
    override fun close() = synchronized(this) { rest(); if (small != 0L) { Raw.close(small); small = 0 } }

    companion object {
        /** The JPEG every camera puts inside its RAW file, upright. */
        fun preview(f: File, side: Int = 0, turn: Boolean = true): Bitmap? {
            val h = Raw.open(f.path); if (h == 0L) return null
            try { val b = Raw.thumb(h) ?: return null; val o = BitmapFactory.Options(); if (side > 0) { o.inJustDecodeBounds = true; BitmapFactory.decodeByteArray(b, 0, b.size, o); o.inJustDecodeBounds = false; o.inSampleSize = 1; while (maxOf(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= side) o.inSampleSize *= 2 }
                o.inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
                val p = BitmapFactory.decodeByteArray(b, 0, b.size, o) ?: return null; val t = Raw.turned(h)
                return if (!turn || t == 0 || (t != 3 && p.height > p.width)) p else Bitmap.createBitmap(p, 0, 0, p.width, p.height, android.graphics.Matrix().apply { postRotate(when (t) { 3 -> 180f; 5 -> 270f; else -> 90f }) }, false)
            } finally { Raw.close(h) } }
    }
}
