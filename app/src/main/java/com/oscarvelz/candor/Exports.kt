package com.oscarvelz.candor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.max
import kotlin.math.min

/** How a photo leaves the app. The last choice is remembered. */
data class Out(
    val format: Photos.Format = Photos.Format.JPEG, val side: Int = 0, val quality: Int = 95,
    val details: Int = KEEP, val border: Int = 0, val borderSize: Int = 4, val sign: String = ""
) {
    /** Size of the finished picture for a [w] x [h] one, its border included. */
    fun size(w: Int, h: Int): Pair<Int, Int> {
        val k = if (side in 1 until max(w, h)) side / max(w, h).toFloat() else 1f
        return max(1, Math.round(w * k)) to max(1, Math.round(h * k))
    }

    fun keep(ctx: Context) = ctx.getSharedPreferences("out", Context.MODE_PRIVATE).edit().putString("format", format.name).putInt("side", side).putInt("quality", quality)
        .putInt("details", details).putInt("border", border).putInt("borderSize", borderSize).putString("sign", sign).apply()

    companion object {
        const val KEEP = 0; const val NO_PLACE = 1; const val NONE = 2
        fun last(ctx: Context): Out = ctx.getSharedPreferences("out", Context.MODE_PRIVATE).let { p ->
            Out(Photos.Format.values().firstOrNull { it.name == p.getString("format", "") } ?: Photos.Format.JPEG, p.getInt("side", 0), p.getInt("quality", 95), p.getInt("details", KEEP), p.getInt("border", 0), p.getInt("borderSize", 4), p.getString("sign", "") ?: "") }
    }
}

object Exports {
    /** Size, border and signature, in that order, so a border and a signature are as sharp as the file. */
    fun finish(full: Bitmap, o: Out): Bitmap {
        var b = full
        val (w, h) = o.size(b.width, b.height)
        if (w != b.width || h != b.height) b = Frames.sized(b, w, h)
        val clear = b.hasAlpha() && o.format == Photos.Format.JPEG
        if (o.border == 0 && o.sign.isBlank() && !clear) return b
        // The border goes inside the size that was asked for.
        val p = if (o.border == 0) 0 else Math.round(min(w, h) * o.borderSize / 100f)
        val c0 = if (o.border == 2) Color.BLACK else Color.WHITE
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val c = Canvas(out)
        if (o.border != 0 || clear) c.drawColor(c0)
        val k = min((w - 2f * p) / w, (h - 2f * p) / h); val iw = max(1, Math.round(w * k)); val ih = max(1, Math.round(h * k))
        c.drawBitmap(if (p == 0) b else Frames.sized(b, iw, ih), (w - iw) / 2f, (h - ih) / 2f, null)
        if (o.sign.isNotBlank()) {
            val s = max(9f, min(w, h) * 0.028f)
            val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = s; typeface = Texts.fonts[2].face; color = Color.WHITE; alpha = 215; textAlign = Paint.Align.RIGHT; setShadowLayer(s * 0.18f, 0f, s * 0.05f, 0xB0000000.toInt()) }
            c.drawText(o.sign, (w + iw) / 2f - s * 0.9f, (h + ih) / 2f - s * 0.9f, t)
        }
        if (o.border != 0 || !b.hasAlpha() || clear) out.setHasAlpha(false)
        return out
    }

    /** The size of the file, by really writing it and counting. */
    fun bytes(b: Bitmap, o: Out): Long { var n = 0L
        Photos.encode(b, o.format, o.quality, object : java.io.OutputStream() { override fun write(x: Int) { n++ }; override fun write(x: ByteArray, off: Int, len: Int) { n += len } }); return n }

    fun words(bytes: Long): String = if (bytes >= 10_000_000) "${Math.round(bytes / 1e6)} MB" else if (bytes >= 1_000_000) "%.1f MB".format(java.util.Locale.US, bytes / 1e6) else "${max(1, bytes / 1000)} KB"
}
