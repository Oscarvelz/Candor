package com.oscarvelz.candor

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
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
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) }
    }

    private var renderGap = 24f

    private fun cells(count: Int, w: Int, h: Int): List<RectF> {
        val g = renderGap
        return when {
            layoutIdx == 1 -> { // row
                val cw = (w - g * (count + 1)) / count
                (0 until count).map { i -> RectF(g + i * (cw + g), g, g + i * (cw + g) + cw, h - g) }
            }
            layoutIdx == 2 -> { // column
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

    private fun render(target: Int): Bitmap {
        val aspect = when (layoutIdx) { 1 -> 16f / 10f; 2 -> 10f / 16f; else -> 1f }
        val w = if (aspect >= 1) target else (target * aspect).toInt()
        val h = if (aspect >= 1) (target / aspect).toInt() else target
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(bgColor)
        renderGap = gapPx * (w / 1000f)
        val rects = cells(photos.size, w, h)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        photos.forEachIndexed { i, bmp ->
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
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Pal.bgDeep)
            if (photos.size < 2 || width == 0) return
            val rendered = render(min(width, 1000))
            val s = min(width.toFloat() / rendered.width, height.toFloat() / rendered.height)
            val dw = rendered.width * s; val dh = rendered.height * s
            canvas.drawBitmap(rendered, null, RectF((width - dw) / 2, (height - dh) / 2, (width + dw) / 2, (height + dh) / 2),
                Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.bg) }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; padAll(12, 10, 12, 6)
        }
        val back = TextView(this).apply { text = "‹"; textSize = 30f; setTextColor(Pal.text); padAll(6, 0, 10, 4) }
        back.setOnClickListener { finish() }
        top.addView(back)
        top.addView(TextView(this).apply {
            text = "COLLAGE"; tSection(); textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val save = TextView(this).apply { text = "Save"; styleGoldButton(); textSize = 14f }
        save.setOnClickListener { export() }
        top.addView(save)
        root.addView(top)

        preview = CollageView()
        preview.photos = photos
        preview.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        root.addView(preview)

        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(14, 8, 14, 14) }
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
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
        panel.addView(chips)

        val gapRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        gapRow.addView(TextView(this).apply {
            text = "Gaps"; tBody(); textSize = 13f
            layoutParams = LinearLayout.LayoutParams(dp(92), ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        gapRow.addView(SeekBar(this).apply {
            max = 80; progress = gapPx; tintSeek()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) { gapPx = p; preview.invalidate() } }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        panel.addView(gapRow)

        val bgRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        listOf(Color.parseColor("#100F13"), Color.WHITE, Pal.accent, Color.parseColor("#5A1F1F")).forEach { c ->
            bgRow.addView(View(this).apply {
                background = cardBg(c, if (bgColor == c) Pal.accent else Pal.borderQuiet, 10)
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(8) }
                setOnClickListener { bgColor = c; preview.invalidate(); buildUi() }
            })
        }
        panel.addView(bgRow)
        root.addView(panel)

        progressWrap = FrameLayout(this).apply {
            setBackgroundColor(0xB3000000.toInt()); visibility = View.GONE
            addView(ProgressBar(this@CollageActivity).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(Pal.accent)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        val frame = FrameLayout(this)
        frame.addView(root)
        frame.addView(progressWrap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(frame)
    }

    private fun buildUiRefresh(chips: LinearLayout) {
        for (i in 0 until chips.childCount) {
            val chip = chips.getChildAt(i) as TextView
            chip.styleChip(chip.tag == layoutIdx)
        }
    }

    private fun export() {
        showProgress("Saving collage")
        executor.execute {
            val out = render(2400)
            val name = "Candor_collage_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Candor")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            var ok = false
            if (uri != null) contentResolver.openOutputStream(uri)?.use { s ->
                out.compress(Bitmap.CompressFormat.JPEG, 95, s); ok = true
            }
            runOnUiThread {
                hideProgress()
                if (ok) {
                    toast("Saved to Pictures/Candor")
                    AlertDialog.Builder(this)
                        .setTitle("Collage saved")
                        .setMessage("It is in your gallery, in the Candor folder.")
                        .setPositiveButton("Share") { _, _ ->
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(share, "Share collage"))
                        }
                        .setNegativeButton("Done", null).show()
                } else toast("Save failed")
            }
        }
    }

    private fun showProgress(label: String) { progressWrap.visibility = View.VISIBLE }
    private fun hideProgress() { progressWrap.visibility = View.GONE }
    private fun toast(s: String) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }
}
