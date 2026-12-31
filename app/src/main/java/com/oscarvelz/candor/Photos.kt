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
    const val MAX_SIDE = 4096

    /**
     * Decode upright, in sRGB, at most [maxSide] on the long side. The old
     * reader could only halve, so a 6000 px photo came in at 3000; this
     * one lands on the size asked for.
     */
    fun decode(ctx: Context, uri: Uri, maxSide: Int = MAX_SIDE): Bitmap? {
        val cr = ctx.contentResolver
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        val big = max(o.outWidth, o.outHeight)
        if (big <= 0) return null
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
        if (s < 1f) rot.postScale(s, s)
        if (!rot.isIdentity) b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, rot, true)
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

    /** Write to Pictures/Candor. Returns null, and leaves nothing behind, when it could not be written whole. */
    fun save(ctx: Context, b: Bitmap, name: String, format: Format, quality: Int = 95): Uri? {
        val cr = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.${format.ext}")
            put(MediaStore.Images.Media.MIME_TYPE, format.mime)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Candor")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        val cf = when (format) {
            Format.PNG -> Bitmap.CompressFormat.PNG
            Format.WEBP -> if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
            Format.JPEG -> Bitmap.CompressFormat.JPEG
        }
        val ok = try { cr.openOutputStream(uri)?.use { b.compress(cf, quality, it) } ?: false } catch (e: Exception) { false }
        if (!ok) { try { cr.delete(uri, null, null) } catch (e: Exception) { }; return null }
        if (Build.VERSION.SDK_INT >= 29) cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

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
