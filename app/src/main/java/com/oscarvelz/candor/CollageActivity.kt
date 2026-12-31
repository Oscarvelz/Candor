package com.oscarvelz.candor

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.media.ExifInterface
import android.widget.ImageView
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** Collage: 2 to 4 photos in a row, a column, or a grid. Renders at
 *  2400px on the long side and saves to Pictures/Candor. */
class CollageActivity : Activity() {

    companion object { const val EXTRA_URIS = "uris" }

    private val executor = Executors.newSingleThreadExecutor()
    private var photos: List<Bitmap> = emptyList()
    private var layoutIdx = 0   // 0 auto grid, 1 row, 2 column
    private var gapPx = 24
    private var bgColor = Color.parseColor("#100F13")
    private lateinit var preview: CollageView
    private lateinit var progressWrap: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dressWindow()
        buildUi()
        val uris = intent.getStringArrayExtra(EXTRA_URIS)?.map { Uri.parse(it) } ?: emptyList()
        showProgress("Loading photos")
        executor.execute {
            val loaded = uris.mapNotNull { decode(it) }
            runOnUiThread {
                hideProgress()
                if (loaded.size < 2) { toast("Pick at least two photos"); finish() }
                else { photos = loaded; preview.photos = loaded; preview.invalidate() }
            }
        }
    }

    private fun decode(uri: Uri): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        while (max(opts.outWidth, opts.outHeight) / sample > 1600) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) } ?: return null
        // Phone cameras store portraits sideways plus an EXIF turn; the
        // editor honoured it, the collage did not, so photos lay on their side.
        val rot = try {
            contentResolver.openInputStream(uri)?.use { input ->
                when (ExifInterface(input).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (e: Exception) { 0f }
        if (rot == 0f) return bmp
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rot) }, true)
    }

    /** gap is passed in, never shared: the preview (UI thread) and the
     *  export (worker thread) each render with their own gap. */
    private fun cells(count: Int, w: Int, h: Int, g: Float, layout: Int): List<RectF> {
        return when {
            layout == 1 -> { // row
                val cw = (w - g * (count + 1)) / count
                (0 until count).map { i -> RectF(g + i * (cw + g), g, g + i * (cw + g) + cw, h - g) }
            }
            layout == 2 -> { // column
                val ch = (h - g * (count + 1)) / count
                (0 until count).map { i -> RectF(g, g + i * (ch + g), w - g, g + i * (ch + g) + ch) }
            }
            count == 2 -> {
                val cw = (w - g * 3) / 2
                (0 until 2).map { i -> RectF(g + i * (cw + g), g, g + i * (cw + g) + cw, h - g) }
            }
            else -> { // grid 2x2 (3 photos: third spans the bottom)
                val cw = (w - g * 3) / 2; val ch = (h - g * 3) / 2
                val list = mutableListOf(
                    RectF(g, g, g + cw, g + ch),
                    RectF(2 * g + cw, g, w - g, g + ch)
                )
                if (count == 3) list.add(RectF(g, 2 * g + ch, w - g, h - g))
                else {
                    list.add(RectF(g, 2 * g + ch, g + cw, h - g))
                    list.add(RectF(2 * g + cw, 2 * g + ch, w - g, h - g))
                }
                list
            }
        }
    }

    private fun render(target: Int, layout: Int = layoutIdx, gapUnits: Int = gapPx, ground: Int = bgColor,
                       pics: List<Bitmap> = photos): Bitmap {
        val aspect = when (layout) { 1 -> 16f / 10f; 2 -> 10f / 16f; else -> 1f }
        val w = if (aspect >= 1) target else (target * aspect).toInt()
        val h = if (aspect >= 1) (target / aspect).toInt() else target
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(ground)
        val rects = cells(pics.size, w, h, gapUnits * (w / 1000f), layout)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        pics.forEachIndexed { i, bmp ->
            val r = rects[i]
            val scale = max(r.width() / bmp.width, r.height() / bmp.height)
            val src = RectF((bmp.width - r.width() / scale) / 2, (bmp.height - r.height() / scale) / 2,
                (bmp.width + r.width() / scale) / 2, (bmp.height + r.height() / scale) / 2)
            c.save(); c.clipRect(r)
            c.drawBitmap(bmp, android.graphics.Rect(src.left.toInt(), src.top.toInt(), src.right.toInt(), src.bottom.toInt()), r, paint)
            c.restore()
        }
        return out
    }

    inner class CollageView : View(this@CollageActivity) {
        var photos: List<Bitmap> = emptyList()
        // The preview was re-rendered into a new bitmap on every frame of a
        // gap drag. It is now rendered once per change of its inputs.
        private var cache: Bitmap? = null
        private var cacheKey: List<Any>? = null
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Pal.bgDeep)
            if (photos.size < 2 || width == 0) return
            val key = listOf(min(width, 1000), layoutIdx, gapPx, bgColor, photos.size, System.identityHashCode(photos))
            if (cache == null || key != cacheKey) { cache = render(min(width, 1000), pics = photos); cacheKey = key }
            val rendered = cache!!
            val s = min(width.toFloat() / rendered.width, height.toFloat() / rendered.height)
            val dw = rendered.width * s; val dh = rendered.height * s
            canvas.drawBitmap(rendered, null, RectF((width - dw) / 2, (height - dh) / 2, (width + dw) / 2, (height + dh) / 2),
                Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    private lateinit var progressLabel: TextView
    private lateinit var swatchRow: LinearLayout
    private val swatches = listOf(Color.parseColor("#100F13"), Color.WHITE, Pal.accent, Color.parseColor("#5A1F1F"))

    private fun full(topDp: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(topDp) }

    /** A labelled card, like the editor's panel sections: no loose label or bare bar on the ground. */
    private fun section(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBg(Pal.sunken, Pal.borderQuiet, 16)
        padAll(12, 10, 12, 12)
        layoutParams = full(10)
        addView(TextView(this@CollageActivity).apply { text = title; tSection() })
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.bg) }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            padAll(6, 6, 6, 6)
            background = cardBg(Pal.card, Pal.borderQuiet, 18)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(10), dp(10), dp(10), dp(2))
            }
        }
        val back = ImageView(this).apply {
            setImageDrawable(resources.getDrawable(R.drawable.ic_back, theme))
            setColorFilter(Pal.text)
            background = pressBare(12)
            padAll(12, 12, 12, 12)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(4) }
            setOnClickListener { finish() }
        }
        top.addView(back)
        top.addView(TextView(this).apply {
            text = "Collage"; tPanelTitle(); textSize = 19f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val save = TextView(this).apply {
            text = "Save"; styleGoldButton(); padAll(22, 12, 22, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        }
        save.setOnClickListener { export() }
        top.addView(save)
        root.addView(top)

        preview = CollageView()
        preview.photos = photos
        val canvasFrame = FrameLayout(this).apply {
            background = cardBg(Pal.bgDeep, Pal.borderQuiet, 20)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                setMargins(dp(10), dp(6), dp(10), dp(2))
            }
        }
        canvasFrame.addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            setMargins(dp(6), dp(6), dp(6), dp(6))
        })
        root.addView(canvasFrame)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Pal.card, Pal.border, 20)
            padAll(14, 6, 14, 14)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(10), dp(6), dp(10), dp(10))
            }
        }
        val layoutSec = section("LAYOUT")
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = full(8) }
        listOf("Grid", "Row", "Column").forEachIndexed { idx, label ->
            val chip = TextView(this).apply {
                text = label
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) }
                styleChip(idx == layoutIdx)
                setOnClickListener { layoutIdx = idx; buildUiRefresh(chips); preview.invalidate() }
                tag = idx
            }
            chips.addView(chip)
        }
        flushRow(chips)
        layoutSec.addView(chips)
        panel.addView(layoutSec)

        val gapSec = section("GAPS")
        val gapVal = TextView(this).apply {
            text = gapPx.toString(); setTextColor(Pal.accentBright); textSize = 13f; typeface = Type.uiMedium
        }
        val gapHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = full(6) }
        gapHead.addView(TextView(this).apply {
            text = "Space between photos"; tBody(); textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        gapHead.addView(gapVal)
        gapSec.addView(gapHead)
        gapSec.addView(SeekBar(this).apply {
            max = 80; progress = gapPx; tintSeek()
            layoutParams = full(2)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) { gapPx = p; gapVal.text = p.toString(); preview.invalidate() }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        panel.addView(gapSec)

        val bgSec = section("GROUND")
        swatchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = full(8) }
        bgSec.addView(swatchRow)
        panel.addView(bgSec)
        refreshSwatches()
        root.addView(panel)

        progressWrap = FrameLayout(this).apply {
            setBackgroundColor(Pal.scrim); visibility = View.GONE; isClickable = true
            val inner = LinearLayout(this@CollageActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                background = cardBg(Pal.card, Pal.border, 20)
                padAll(28, 22, 28, 20)
                minimumWidth = dp(200)
            }
            inner.addView(ProgressBar(this@CollageActivity).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(Pal.accent)
            })
            progressLabel = TextView(this@CollageActivity).apply {
                tBody(); gravity = Gravity.CENTER; setTextColor(Pal.accentBright)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
            }
            inner.addView(progressLabel)
            addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        val frame = FrameLayout(this)
        frame.addView(root)
        frame.addView(progressWrap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(frame)
    }

    /** Swatches repaint in place; until 1.3.1 a tap rebuilt the whole screen. */
    private fun refreshSwatches() {
        swatchRow.removeAllViews()
        swatches.forEach { c ->
            swatchRow.addView(View(this).apply {
                background = pressBg(c, if (bgColor == c) Pal.accent else Pal.borderQuiet, 12)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(10) }
                setOnClickListener { bgColor = c; refreshSwatches(); preview.invalidate() }
            })
        }
    }

    private fun buildUiRefresh(chips: LinearLayout) {
        for (i in 0 until chips.childCount) {
            val chip = chips.getChildAt(i) as TextView
            chip.styleChip(chip.tag == layoutIdx)
        }
    }

    private fun export() {
        if (photos.size < 2) return
        // Android 8 and 9 need the storage grant before MediaStore takes a
        // file; the editor asked for it, the collage did not, so saving failed.
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 42)
            toast("Allow storage once, then press Save again")
            return
        }
        showProgress("Saving collage")
        val layout = layoutIdx; val gap = gapPx; val ground = bgColor; val pics = photos
        executor.execute {
            var ok = false
            var uri: Uri? = null
            try {
                val out = render(2400, layout, gap, ground, pics)
                val name = "Candor_collage_${System.currentTimeMillis()}.jpg"
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Candor")
                }
                uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    ok = contentResolver.openOutputStream(uri)?.use { s -> out.compress(Bitmap.CompressFormat.JPEG, 95, s) } ?: false
                    if (!ok) contentResolver.delete(uri, null, null)
                }
            } catch (e: Throwable) {
                ok = false
                uri?.let { try { contentResolver.delete(it, null, null) } catch (x: Exception) { } }
            }
            val saved = uri
            runOnUiThread {
                hideProgress()
                if (ok && saved != null) {
                    AlertDialog.Builder(this)
                        .setTitle("Collage saved")
                        .setMessage("It is in your gallery, in the Candor folder.")
                        .setPositiveButton("Share") { _, _ ->
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, saved)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(share, "Share collage"))
                        }
                        .setNegativeButton("Done", null).show()
                } else toast("Save failed")
            }
        }
    }

    private fun showProgress(label: String) { progressLabel.text = label; progressWrap.visibility = View.VISIBLE }
    private fun hideProgress() { progressWrap.visibility = View.GONE }
    private fun toast(s: String) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }
}
