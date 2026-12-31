package com.oscarvelz.candor

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlin.math.max

/** Photos in and out of the phone's gallery. One way in, one way out, for every screen. */
object Photos {
    /**
     * How many pixels this phone can edit at once. Nothing is made smaller
     * below that: 24 megapixels on a phone with 6 GB, 50 with 12. Until 1.4.0
     * every photo was cut down to 4096 px.
     */
    fun limit(ctx: Context): Long {
        val m = android.app.ActivityManager.MemoryInfo(); (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(m)
        return (m.totalMem / 240).coerceIn(12_600_000L, 60_000_000L)
    }

    /** Longest and shortest side as they stand in the file, or null. */
    fun size(ctx: Context, uri: Uri): Pair<Int, Int>? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        return if (o.outWidth <= 0) null else max(o.outWidth, o.outHeight) to kotlin.math.min(o.outWidth, o.outHeight)
    }

    /**
     * Decode upright, in sRGB, as large as [limit] allows, or at most [side] on the long side. The old
     * reader could only halve, so a 6000 px photo came in at 3000; this
     * one lands on the size asked for.
     */
    fun decode(ctx: Context, uri: Uri, side: Int = 0): Bitmap? {
        // Android would hand back the small JPEG inside a RAW file and say nothing.
        if (Raw.isRaw(ctx, uri)) return Raw.picture(ctx, uri, side)
        val cr = ctx.contentResolver
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        val big = max(o.outWidth, o.outHeight)
        if (big <= 0) return null
        val fit = Math.sqrt(limit(ctx) / (o.outWidth.toDouble() * o.outHeight))
        val most = if (fit >= 1) big else (big * fit).toInt()
        val maxSide = if (side > 0) kotlin.math.min(side, most) else most
        var sample = 1
        while (big / (sample * 2) >= maxSide) sample *= 2
        val o2 = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        var b = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) } ?: return null
        val rot = try {
            cr.openInputStream(uri)?.use { orientation(ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) } ?: Matrix()
        } catch (e: Exception) { Matrix() }
        val s = maxSide / max(b.width, b.height).toFloat()
        if (s < 1f) b = Frames.sized(b, Math.round(b.width * s), Math.round(b.height * s))
        // Quarter turns and mirrors move whole pixels.
        if (!rot.isIdentity) b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, rot, false)
        return if (b.config == Bitmap.Config.ARGB_8888 && b.isMutable) b else Imaging.copy(b)
    }

    /** All eight EXIF orientations, the mirrored four included. */
    fun orientation(tag: Int): Matrix = Matrix().apply {
        when (tag) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
        }
    }

    enum class Format(val label: String, val ext: String, val mime: String) {
        JPEG("JPEG", "jpg", "image/jpeg"), PNG("PNG", "png", "image/png"), WEBP("WebP", "webp", "image/webp")
    }

    /** The camera's own notes about a photo: where they come from, and whether the place goes along. */
    class Details(val from: Uri, val place: Boolean)
    /** A finished file: where it is, how large, its fingerprint, and whether the details went in. */
    class Saved(val uri: Uri, val bytes: Long, val sha: String, val details: Boolean)

    /** From this quality on, a JPEG keeps its color at full detail; below it, size matters more. */
    const val FULL_COLOR = 90

    fun encode(b: Bitmap, format: Format, quality: Int, out: java.io.OutputStream): Boolean {
        if (format == Format.JPEG && quality >= FULL_COLOR) { com.oscarvelz.candor.engine.Jpeg.write(b.width, b.height, quality, out) { y, r -> b.getPixels(r, 0, b.width, 0, y, b.width, 1) }; return true }
        return b.compress(when (format) {
            Format.PNG -> Bitmap.CompressFormat.PNG
            Format.WEBP -> if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
            Format.JPEG -> Bitmap.CompressFormat.JPEG
        }, quality, out)
    }

    /** Write to Pictures/Candor. Returns null, and leaves nothing behind, when it could not be written whole. */
    fun save(ctx: Context, b: Bitmap, name: String, format: Format, quality: Int = 95, details: Details? = null): Saved? {
        // Finished in a private file first: only a whole photo ever reaches the gallery.
        val t = java.io.File(ctx.cacheDir, "out-${System.nanoTime()}.${format.ext}")
        try {
            if (!t.outputStream().buffered(1 shl 16).use { encode(b, format, quality, it) }) return null
            val kept = details != null && carry(ctx, details, t, b.width, b.height)
            val cr = ctx.contentResolver
            val v = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "$name.${format.ext}")
                put(MediaStore.Images.Media.MIME_TYPE, format.mime)
                if (Build.VERSION.SDK_INT >= 29) { put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Candor"); put(MediaStore.Images.Media.IS_PENDING, 1) }
            }
            val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
            val ok = try { cr.openOutputStream(uri)?.use { o -> t.inputStream().use { it.copyTo(o, 1 shl 16) } } != null } catch (e: Exception) { false }
            if (!ok) { try { cr.delete(uri, null, null) } catch (e: Exception) { }; return null }
            if (Build.VERSION.SDK_INT >= 29) cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return Saved(uri, t.length(), Pack.sha256(t), kept)
        } finally { t.delete() }
    }

    private val TAGS = listOf(ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, "LensMake", "LensModel", ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        "OffsetTime", "OffsetTimeOriginal", "SubSecTimeOriginal", ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, "PhotographicSensitivity", ExifInterface.TAG_FOCAL_LENGTH, "FocalLengthIn35mmFilm",
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_APERTURE_VALUE, ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT)
    private val PLACE = listOf(ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP)

    /** Copy camera, lens, exposure and date into the finished file. The picture is already upright, so its orientation is plain. */
    private fun carry(ctx: Context, d: Details, to: java.io.File, w: Int, h: Int): Boolean = try {
        val a = ctx.contentResolver.openInputStream(d.from)!!.use { ExifInterface(it) }; val b = ExifInterface(to.absolutePath); var n = 0
        for (t in if (d.place) TAGS + PLACE else TAGS) a.getAttribute(t)?.let { b.setAttribute(t, it); n++ }
        if (n > 0) { b.setAttribute(ExifInterface.TAG_ORIENTATION, "1"); b.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, "$w"); b.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, "$h"); b.setAttribute(ExifInterface.TAG_SOFTWARE, "Candor"); b.saveAttributes() }
        n > 0
    } catch (e: Exception) { false }

    fun hasDetails(ctx: Context, f: Uri): Boolean = try { val a = ctx.contentResolver.openInputStream(f)!!.use { ExifInterface(it) }; TAGS.any { a.getAttribute(it) != null } } catch (e: Exception) { false }

    fun needsGrant(a: Activity): Boolean = Build.VERSION.SDK_INT < 29 &&
        a.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED

    fun savedDialog(a: Activity, title: String, message: String, uris: List<Uri>, mime: String) {
        AlertDialog.Builder(a).setTitle(title).setMessage(message)
            .setPositiveButton("Share") { _, _ ->
                val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris[0]) }
                else Intent(Intent.ACTION_SEND_MULTIPLE).apply { putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)) }
                i.type = mime; i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                a.startActivity(Intent.createChooser(i, "Share"))
            }
            .setNegativeButton("Done", null).show()
    }
}
