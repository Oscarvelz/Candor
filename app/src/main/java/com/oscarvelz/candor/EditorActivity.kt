package com.oscarvelz.candor

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

class EditorActivity : Activity() {

    companion object {
        const val EXTRA_URI = "uri"
        const val EXTRA_TOOL = "tool"
        const val EXTRA_DRAFT = "draft"
    }

    private lateinit var view: EditorView
    private lateinit var panel: LinearLayout
    private lateinit var rail: LinearLayout
    private lateinit var progressWrap: FrameLayout
    private lateinit var progressLabel: TextView
    private lateinit var undoBtn: ImageView
    private lateinit var redoBtn: ImageView
    private lateinit var stripScroll: ScrollView
    private lateinit var strip: LinearLayout

    private val executor = Executors.newSingleThreadExecutor()
    private var original: Bitmap? = null
    private var draftId: String? = null
    private var dirty = false
    private var tool = "view"

    private lateinit var histDir: File
    private val undoDirs = mutableListOf<File>()
    private val redoDirs = mutableListOf<File>()

    // adjust state: brightness, contrast, saturation, warmth, fade, sharpness
    private val adj = intArrayOf(0, 0, 0, 0, 0, 0)
    private var filterIdx = 0
    private var cutTolerance = 22

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dressWindow()
        histDir = File(cacheDir, "hist-${System.currentTimeMillis()}").apply { mkdirs() }
        buildUi()
        val draftIdExtra = intent.getStringExtra(EXTRA_DRAFT)
        val uriStr = intent.getStringExtra(EXTRA_URI)
        val startTool = intent.getStringExtra(EXTRA_TOOL) ?: "view"
        runWork("Opening photo") {
            if (draftIdExtra != null) {
                val d = Drafts.list(this).firstOrNull { it.id == draftIdExtra }
                if (d != null) {
                    draftId = d.id
                    val w = Drafts.loadWork(d); val o = Drafts.loadOrig(d)
                    if (w != null && o != null) {
                        original = o
                        val layers = Drafts.loadLayers(d)
                        val pLayers = Drafts.loadPlayers(d)
                        runOnUiThread {
                            view.original = o; view.image = w; view.layers.clear(); view.layers.addAll(layers)
                            view.pLayers.clear(); view.pLayers.addAll(pLayers)
                            selectTool(startTool)
                        }
                        return@runWork
                    }
                }
            }
            if (uriStr != null) {
                val bmp = decodeUri(Uri.parse(uriStr))
                if (bmp != null) {
                    original = bmp
                    runOnUiThread { view.original = bmp; view.image = Imaging.copy(bmp); selectTool(startTool) }
                } else runOnUiThread { toast("Could not open that photo"); finish() }
            } else runOnUiThread { finish() }
        }
    }

    // ---------- UI ----------

    private fun buildUi() {
        // Canvas first: the photo takes the majority of the screen on a
        // phone, and on a tablet (or any wide screen) the panel moves to
        // the right as its own full-height card.
        val wide = resources.displayMetrics.widthPixels.toFloat() / resources.displayMetrics.density >= 600f
        val root = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setBackgroundColor(Pal.bg)
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (wide) root.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        else root.addView(left, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            padAll(6, 6, 6, 6)
            background = cardBg(Pal.card, Pal.borderQuiet, 18)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(10), dp(10), dp(10), dp(2))
            }
        }
        val back = familyIcon(R.drawable.ic_back) { exitEditor() }
        back.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(4) }
        top.addView(back)
        top.addView(TextView(this).apply {
            text = "Candor"; tPanelTitle(); textSize = 19f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        // Button families, not a stretched row: History is one card holding
        // Undo and Redo; Before is its own icon card; Save stands alone.
        // Every target is at least 48dp.
        val histCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardBg(Pal.sunken, Pal.borderQuiet, 14)
            padAll(3, 3, 3, 3)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
        }
        undoBtn = familyIcon(R.drawable.ic_undo) { undo() }
        redoBtn = familyIcon(R.drawable.ic_redo) { redo() }
        histCard.addView(undoBtn); histCard.addView(redoBtn)
        top.addView(histCard)
        val compare = familyIcon(R.drawable.ic_eye, carded = true) {}
        compare.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(8) }
        compare.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> view.showOriginal = true
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> view.showOriginal = false
            }
            true
        }
        top.addView(compare)
        val save = TextView(this).apply {
            text = "Save"; styleGoldButton(); textSize = 15f
            padAll(22, 12, 22, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        }
        save.setOnClickListener { export() }
        top.addView(save)
        left.addView(top)

        view = EditorView(this)
        view.onLayerSelected = { runOnUiThread { if (tool == "text") showTextPanel() } }
        view.onPLayerSelected = { runOnUiThread { if (tool == "layers") showLayersPanel() } }
        view.onPLayerChanged = { dirty = true }
        view.onPLayerDragStart = { pushHistory() }
        view.onTextDragStart = { pushHistory() }
        view.onTextChanged = { dirty = true }
        view.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            setMargins(dp(6), dp(6), dp(6), dp(6))
        }
        val canvasFrame = FrameLayout(this).apply {
            background = cardBg(Pal.bgDeep, Pal.borderQuiet, 20)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, if (wide) 1f else 1.6f).apply {
                setMargins(dp(10), dp(6), dp(10), dp(2))
            }
        }
        canvasFrame.addView(view)
        // The layer strip: small thumbnails docked on the left of the
        // canvas, Photoshop style. Top of the stack first, base last.
        strip = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(5, 6, 5, 6) }
        stripScroll = ScrollView(this).apply {
            addView(strip)
            background = cardBg(Pal.card, Pal.borderQuiet, 14)
            isVerticalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                (resources.displayMetrics.heightPixels * 0.40f).toInt(),
                Gravity.START or Gravity.CENTER_VERTICAL
            ).apply { leftMargin = dp(8) }
        }
        canvasFrame.addView(stripScroll)
        left.addView(canvasFrame)

        rail = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; padAll(2, 2, 2, 2) }
        left.addView(HorizontalScrollView(this).apply {
            addView(rail); isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(10), dp(6), dp(10), dp(2))
            }
        })

        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(14, 12, 14, 12) }
        val panelScroll = ScrollView(this).apply {
            addView(panel)
            isFillViewport = false
            background = cardBg(Pal.card, Pal.border, 20)
            layoutParams = if (wide) {
                LinearLayout.LayoutParams(dp(400), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    setMargins(0, dp(10), dp(10), dp(10))
                }
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.9f).apply {
                    setMargins(dp(10), dp(6), dp(10), dp(10))
                }
            }
        }
        if (wide) root.addView(panelScroll) else left.addView(panelScroll)

        progressWrap = FrameLayout(this).apply {
            setBackgroundColor(Pal.scrim); visibility = View.GONE
            isClickable = true   // the scrim swallows taps while work runs
            val inner = LinearLayout(this@EditorActivity).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                background = cardBg(Pal.card, Pal.border, 20)
                padAll(28, 22, 28, 20)
                minimumWidth = dp(200)
            }
            inner.addView(ProgressBar(this@EditorActivity).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(Pal.accent)
            })
            progressLabel = TextView(this@EditorActivity).apply {
                tBody(); gravity = Gravity.CENTER; text = "Working"; setTextColor(Pal.accentBright)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
            }
            inner.addView(progressLabel)
            addView(inner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        val frame = FrameLayout(this)
        frame.addView(root)
        frame.addView(progressWrap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(frame)
        refreshHistoryButtons()
    }

    /** A 48dp icon button. Inside a family card it sits bare (grouped =
     *  the card is the ground); standing alone it carries its own card. */
    private fun familyIcon(icon: Int, carded: Boolean = false, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageDrawable(resources.getDrawable(icon, theme))
            setColorFilter(Pal.text)
            background = if (carded) pressBg(Pal.sunken, Pal.borderQuiet, 14) else pressBare(12)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            padAll(12, 12, 12, 12)
            setOnClickListener { onClick() }
        }

    private val toolIcons = mapOf(
        "view" to R.drawable.ic_tool_view, "remove" to R.drawable.ic_tool_remove,
        "cutout" to R.drawable.ic_tool_cutout, "tap" to R.drawable.ic_tool_tap,
        "blur" to R.drawable.ic_tool_blur, "move" to R.drawable.ic_tool_move,
        "layers" to R.drawable.ic_tool_layers, "adjust" to R.drawable.ic_tool_adjust,
        "filter" to R.drawable.ic_tool_filter, "crop" to R.drawable.ic_tool_crop,
        "text" to R.drawable.ic_tool_text
    )

    private fun railChip(id: String, label: String) {
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(6)
            }
            padAll(6, 9, 6, 8)
            tag = id
            setOnClickListener { selectTool(id) }
        }
        chip.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(23), dp(23))
            setImageDrawable(resources.getDrawable(toolIcons[id] ?: R.drawable.ic_tool_view, theme))
        })
        chip.addView(TextView(this).apply {
            text = label; textSize = 10.5f; gravity = Gravity.CENTER; typeface = Type.uiMedium; maxLines = 1
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) }
        })
        rail.addView(chip)
    }

    private fun buildRail() {
        rail.removeAllViews()
        listOf("view" to "Tools", "remove" to "Remove", "cutout" to "Cutout", "tap" to "Tap",
            "blur" to "Blur", "move" to "Move", "layers" to "Layers", "adjust" to "Adjust",
            "filter" to "Filter", "crop" to "Crop", "text" to "Text").forEach { (id, label) -> railChip(id, label) }
        for (i in 0 until rail.childCount) {
            val chip = rail.getChildAt(i) as LinearLayout
            val sel = chip.tag == tool
            chip.background = pressBg(if (sel) Pal.accentSoft else Pal.bg, if (sel) Pal.accent else Pal.bg, 14)
            (chip.getChildAt(0) as ImageView).setColorFilter(if (sel) Pal.accentBright else Pal.textSecondary)
            (chip.getChildAt(1) as TextView).setTextColor(if (sel) Pal.accentBright else Pal.textSecondary)
        }
    }

    // ---------- tools ----------

    private fun selectTool(id: String) {
        tool = id
        view.previewMatrix = null
        filterIdx = 0
        when (id) {
            "remove" -> { view.mode = EditMode.REMOVE; showRemovePanel() }
            "cutout" -> {
                view.mode = EditMode.CUTOUT
                view.ensureAlphaMask(original?.let { Imaging.hasTransparency(view.image!!) } ?: false)
                refreshCutPreview()
                showCutoutPanel()
            }
            "tap" -> { view.mode = EditMode.TAP; showTapPanel() }
            "blur" -> { view.mode = EditMode.VIEW; showBlurPanel() }
            "move" -> {
                view.mode = EditMode.MOVE
                view.moveScale = 1f; view.moveDx = 0f; view.moveDy = 0f; moveBg = null
                view.invalidate(); showMovePanel()
            }
            "layers" -> { view.mode = EditMode.LAYERS; showLayersPanel() }
            "adjust" -> { view.mode = EditMode.VIEW; showAdjustPanel() }
            "filter" -> { view.mode = EditMode.VIEW; showFilterPanel() }
            "crop" -> {
                view.mode = EditMode.CROP
                val b = view.image!!
                if (view.cropRect == null) view.cropRect = RectF(0f, 0f, b.width.toFloat(), b.height.toFloat())
                view.invalidate(); showCropPanel()
            }
            "text" -> { view.mode = EditMode.TEXT; showTextPanel() }
            else -> { view.mode = EditMode.VIEW; showHomePanel() }
        }
        buildRail()
        refreshLayerStrip()
    }

    private var panelTarget: LinearLayout? = null
    private var inSection = false

    private fun panelTitle(t: String, sub: String? = null) {
        panel.removeAllViews()
        panelTarget = null; inSection = false
        panel.addView(TextView(this).apply { text = t; tPanelTitle() })
        if (sub != null) panel.addView(TextView(this).apply {
            text = sub; tSecondary()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
        })
    }

    /** A territory card inside the panel: sunken ground, its own label,
     *  and every following actionRow lands inside it until the next one. */
    private fun beginSection(title: String): LinearLayout {
        val sec = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Pal.sunken, Pal.borderQuiet, 16)
            padAll(12, 10, 12, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        sec.addView(TextView(this).apply { text = title.uppercase(); tSection() })
        panel.addView(sec)
        panelTarget = sec; inSection = true
        return sec
    }

    private fun actionRow(vararg views: View) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        views.forEach { row.addView(it) }
        flushRow(row)
        (panelTarget ?: panel).addView(row)
    }

    private fun rowBtn(label: String, gold: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            if (gold) styleGoldButton() else styleGhostButton()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    /** Every slider lives in its own card, with its value shown: no loose
     *  labels or bare bars on the panel ground (the wrap law). */
    private fun sliderRow(label: String, maxV: Int, value: Int, onLive: (Int) -> Unit, onDone: (Int) -> Unit = {},
                          fmt: (Int) -> String = { it.toString() }, onStart: () -> Unit = {}): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(if (inSection) Pal.card else Pal.sunken, Pal.borderQuiet, 14)
            padAll(12, 8, 12, 4)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(TextView(this).apply {
            text = label; tBody(); textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val valTv = TextView(this).apply {
            text = fmt(value); setTextColor(Pal.accentBright); textSize = 13f; typeface = Type.uiMedium
            fontFeatureSettings = "tnum"
        }
        head.addView(valTv)
        card.addView(head)
        val sb = SeekBar(this).apply {
            max = maxV; progress = value; tintSeek()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) { valTv.text = fmt(p); onLive(p) }
                }
                override fun onStartTrackingTouch(s: SeekBar?) { onStart() }
                override fun onStopTrackingTouch(s: SeekBar?) { onDone(progress) }
            })
        }
        card.addView(sb)
        return card
    }

    private fun showHomePanel() {
        panelTitle("Your tools", "Paint, cut, adjust, write. Everything happens on this phone, nothing is uploaded.")
    }

    private fun showRemovePanel() {
        val ai = Pack.has(this, Pack.MIGAN)
        panelTitle("Remove",
            if (ai) "Paint over the person, object or mark that should disappear, then press Remove it (AI). The classical fill stays for tiny marks."
            else "Paint over the person, object or mark that should disappear, then press Remove it. Works best on small and medium marks over even surroundings. The AI fill arrives with the model pack, on the home screen.")
        val imgW = view.image?.width ?: 1000
        panel.addView(sliderRow("Brush", 100, ((view.brushRadiusImg / imgW - 0.01f) / 0.11f * 100).toInt().coerceIn(0, 100),
            onLive = { p -> view.brushRadiusImg = imgW * (0.01f + p / 100f * 0.11f); view.invalidate() }))
        if (ai) {
            actionRow(
                rowBtn("Clear paint", false) { view.clearMask() },
                rowBtn("Remove it (AI)", true) { applyRemoveAi() }
            )
            actionRow(rowBtn("Classical fill", false) { applyRemove() })
        } else {
            val apply = rowBtn("Remove it", true) { applyRemove() }
            val clear = rowBtn("Clear paint", false) { view.clearMask() }
            actionRow(clear, apply)
        }
        view.onStrokeEnd = { }
    }

    private fun applyRemoveAi() {
        if (!view.maskHasPaint()) { toast("Paint over something first"); return }
        val maskBmp = Imaging.copy(view.ensureMask())
        val src = view.image!!
        pushHistory()
        runWork("Removing with AI") {
            val result = Ai.inpaintAi(this@EditorActivity, src, maskBmp)
            runOnUiThread {
                view.image = result; view.clearMask(); dirty = true; refreshHistoryButtons()
            }
        }
    }

    private fun applyRemove() {
        if (!view.maskHasPaint()) { toast("Paint over something first"); return }
        val maskBmp = Imaging.copy(view.ensureMask())
        pushHistory()
        runWork("Removing") {
            val result = Imaging.inpaint(view.image!!, maskBmp)
            runOnUiThread {
                view.image = result; view.clearMask(); dirty = true; refreshHistoryButtons()
            }
        }
    }

    private fun showCutoutPanel() {
        val aiGeneral = Pack.has(this, Pack.ISNET)
        val aiPeople = Pack.has(this, Pack.MODNET)
        panelTitle("Cutout",
            if (aiGeneral) "AI cut reads the whole photo and keeps the subject. People cut is finer on hair. The classical auto cut and the brushes stay for repairs."
            else "Auto cut finds the background from the edges. Then erase what is left, or restore what was taken, with the brush. The AI cut arrives with the model pack, on the home screen.")
        if (aiGeneral) {
            actionRow(
                rowBtn("AI cut", true) { applyAiCut(false) },
                rowBtn("People cut", false) { if (aiPeople) applyAiCut(true) else toast("People cut is part of the pack; it is not on this phone yet") }
            )
        }
        panel.addView(sliderRow("Sensitivity", 60, cutTolerance, onLive = {}, onDone = { p ->
            cutTolerance = p.coerceAtLeast(3); autoCut()
        }))
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        val eraseChip = TextView(this).apply {
            text = "Erase brush"; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) }
            setOnClickListener { view.brushRestore = false; showCutoutPanel() }
        }
        val restoreChip = TextView(this).apply {
            text = "Restore brush"; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { view.brushRestore = true; showCutoutPanel() }
        }
        eraseChip.styleChip(!view.brushRestore); restoreChip.styleChip(view.brushRestore)
        modeRow.addView(eraseChip); modeRow.addView(restoreChip)
        flushRow(modeRow)
        panel.addView(modeRow)
        val imgW = view.image?.width ?: 1000
        panel.addView(sliderRow("Brush", 100, ((view.brushRadiusImg / imgW - 0.01f) / 0.11f * 100).toInt().coerceIn(0, 100),
            onLive = { p -> view.brushRadiusImg = imgW * (0.01f + p / 100f * 0.11f); view.invalidate() }))
        actionRow(
            rowBtn("Auto cut", false) { autoCut() },
            rowBtn("Reset", false) {
                view.alphaMask = null; view.ensureAlphaMask(false); refreshCutPreview()
            },
            rowBtn("Apply cut", true) { applyCut() }
        )
        view.onStrokeEnd = { refreshCutPreview() }
    }

    private fun applyAiCut(people: Boolean) {
        val src = view.image!!
        runWork(if (people) "Cutting people out" else "Cutting out with AI") {
            val m = if (people) Ai.cutoutPeople(this@EditorActivity, src) else Ai.cutoutGeneral(this@EditorActivity, src)
            runOnUiThread {
                view.alphaMask = m; refreshCutPreview()
            }
        }
    }

    private fun autoCut() {
        val tol = cutTolerance
        runWork("Finding the background") {
            val m = Imaging.autoCutMask(view.image!!, tol)
            runOnUiThread {
                view.alphaMask = m; refreshCutPreview()
            }
        }
    }

    private fun refreshCutPreview() {
        val img = view.image ?: return
        val mask = view.alphaMask ?: return
        executor.execute {
            val small = Imaging.scaled(img, 900)
            val sm = Bitmap.createScaledBitmap(mask, small.width, small.height, true)
            val prev = Imaging.applyAlphaMask(small, sm)
            runOnUiThread { if (tool == "cutout") { view.cutPreview = prev; view.invalidate() } }
        }
    }

    private fun applyCut() {
        val mask = view.alphaMask ?: return
        pushHistory()
        runWork("Cutting out") {
            val result = Imaging.applyAlphaMask(view.image!!, Imaging.copy(mask))
            runOnUiThread { view.image = result; dirty = true; refreshHistoryButtons(); refreshCutPreview() }
        }
    }

    private fun updateAdjustPreview() {
        view.previewMatrix = Imaging.adjustMatrix(adj[0], adj[1], adj[2], adj[3], adj[4])
    }

    private fun showAdjustPanel() {
        panelTitle("Adjust", "Sharpness is applied when you press Apply.")
        if (Pack.has(this, Pack.REALESR)) {
            actionRow(rowBtn("Upscale 4x (AI)", true) { applyUpscale() })
            panel.addView(TextView(this).apply {
                text = "Real-ESRGAN: four times the pixels, cleaned as it grows. Photos wider than 1024 are brought to 1024 first, so the result is at most 4096 wide."
                tSecondary()
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
            })
        }
        val names = listOf("Brightness", "Contrast", "Saturation", "Warmth", "Fade")
        for (i in 0..4) {
            panel.addView(sliderRow(names[i], 200, adj[i] + 100, onLive = { p -> adj[i] = p - 100; updateAdjustPreview() }))
        }
        panel.addView(sliderRow("Sharpness", 100, adj[5], onLive = { p -> adj[5] = p }))
        actionRow(
            rowBtn("Reset", false) {
                for (i in adj.indices) adj[i] = 0; view.previewMatrix = null; showAdjustPanel()
            },
            rowBtn("Apply", true) { applyAdjust() }
        )
        updateAdjustPreview()
    }

    private fun applyUpscale() {
        val src = view.image!!
        pushHistory()
        runWork("Upscaling") {
            val result = Ai.upscale(this@EditorActivity, src)
            runOnUiThread {
                view.image = result; dirty = true; refreshHistoryButtons()
                toast("Upscaled to ${result.width} x ${result.height}")
            }
        }
    }

    // ---------- tap select / blur ----------

    private var blurStrength = 55

    private fun showTapPanel() {
        val ready = Pack.has(this, Pack.SAM_ENC) && Pack.has(this, Pack.SAM_DEC)
        if (!ready) {
            panelTitle("Tap select", "Tap any person or object and Candor selects it for you. This needs the AI model pack; download it from the home screen, it is a separate download so the app itself stays small.")
            view.onTapPoint = null
            return
        }
        val hasSel = view.selectMask != null
        panelTitle("Tap select",
            if (hasSel) "Selected. Remove it, keep only it, or tap again to select something else."
            else "Tap the person or object you mean. The first tap on a photo takes longer; the photo is read once and every tap after that is quick.")
        view.onTapPoint = { pt ->
            val src = view.image!!
            runWork("Selecting") {
                try {
                    val m = Ai.selectTap(this@EditorActivity, src, pt)
                    runOnUiThread { view.selectMask = m; view.invalidate(); showTapPanel() }
                } catch (e: Exception) {
                    runOnUiThread { toast("Selection failed: ${e.message ?: "unknown"}") }
                }
            }
        }
        if (hasSel) {
            actionRow(
                rowBtn("Clear", false) { view.selectMask = null; view.tapMarker = null; view.invalidate(); showTapPanel() },
                rowBtn("Keep only this", true) {
                    view.alphaMask = Imaging.copy(view.selectMask!!)
                    selectTool("cutout")
                    toast("Selection loaded in Cutout; press Apply cut")
                }
            )
            actionRow(rowBtn("Remove the selection", false) { removeSelection() })
        }
    }

    private fun removeSelection() {
        val sel = view.selectMask ?: return
        val src = view.image!!
        // Convert the selection (white on black) into a brush mask (white, alpha = strength).
        val px = IntArray(sel.width * sel.height); sel.getPixels(px, 0, sel.width, 0, 0, sel.width, sel.height)
        for (i in px.indices) {
            val lum = (android.graphics.Color.red(px[i]) + android.graphics.Color.green(px[i]) + android.graphics.Color.blue(px[i])) / 3
            px[i] = android.graphics.Color.argb(lum, 255, 255, 255)
        }
        val maskBmp = Bitmap.createBitmap(sel.width, sel.height, Bitmap.Config.ARGB_8888)
        maskBmp.setPixels(px, 0, sel.width, 0, 0, sel.width, sel.height)
        pushHistory()
        if (Pack.has(this, Pack.MIGAN)) {
            runWork("Removing with AI") {
                val result = Ai.inpaintAi(this@EditorActivity, src, maskBmp)
                runOnUiThread {
                    view.selectMask = null; view.tapMarker = null
                    view.image = result; dirty = true; refreshHistoryButtons(); showTapPanel()
                }
            }
        } else {
            runWork("Removing") {
                val result = Imaging.inpaint(src, maskBmp)
                runOnUiThread {
                    view.selectMask = null; view.tapMarker = null
                    view.image = result; dirty = true; refreshHistoryButtons(); showTapPanel()
                }
            }
        }
    }

    // ---------- move ----------

    private var moveBg: Int? = null

    private fun showMovePanel() {
        val hasAlpha = view.image?.let { Imaging.hasTransparency(it) } ?: false
        panelTitle("Move",
            if (hasAlpha) "Drag the subject to place it where you want inside its frame, size it with the slider, and choose what goes behind it."
            else "Drag the photo to reposition it inside its frame, and size it with the slider. Space left empty becomes transparent.")
        panel.addView(sliderRow("Size", 280, ((view.moveScale - 0.2f) / 2.8f * 280).toInt().coerceIn(0, 280),
            onLive = { p -> view.moveScale = 0.2f + p / 280f * 2.8f; view.invalidate() }))
        if (hasAlpha) {
            val bgRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            }
            val options = listOf<Triple<String, Int?, Int>>(
                Triple("None", null, Pal.sunken),
                Triple("White", Color.WHITE, Color.WHITE),
                Triple("Black", Color.BLACK, Color.parseColor("#111111"))
            )
            for ((label, value, swatch) in options) {
                val chip = TextView(this).apply {
                    text = label
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) }
                    styleChip(moveBg == value)
                    setOnClickListener { moveBg = value; showMovePanel() }
                }
                bgRow.addView(chip)
            }
            flushRow(bgRow)
            panel.addView(bgRow)
        }
        actionRow(
            rowBtn("Reset", false) {
                view.moveScale = 1f; view.moveDx = 0f; view.moveDy = 0f; moveBg = null
                view.invalidate(); showMovePanel()
            },
            rowBtn("Apply move", true) { applyMove() }
        )
    }

    private fun applyMove() {
        val src = view.image!!
        val s = view.moveScale; val dx = view.moveDx; val dy = view.moveDy; val bg = moveBg
        pushHistory()
        runWork("Moving") {
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            if (bg != null) c.drawColor(bg)
            val m = Matrix().apply {
                setScale(s, s, src.width / 2f, src.height / 2f)
                postTranslate(dx, dy)
            }
            c.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
            runOnUiThread {
                view.image = out
                view.moveScale = 1f; view.moveDx = 0f; view.moveDy = 0f; moveBg = null
                dirty = true; refreshHistoryButtons(); showMovePanel()
            }
        }
    }

    private fun showBlurPanel() {
        if (!Pack.has(this, Pack.DEPTH)) {
            panelTitle("Portrait blur", "The background melts away and the subject stays sharp, guided by a depth model, with faces protected. This needs the AI model pack; download it from the home screen.")
            return
        }
        panelTitle("Portrait blur", "Depth-guided background blur. Faces are detected and kept sharp, even where the depth map is unsure.")
        panel.addView(sliderRow("Strength", 100, blurStrength, onLive = { p -> blurStrength = p }))
        actionRow(rowBtn("Apply blur", true) { applyBlur() })
    }

    private fun applyBlur() {
        val src = view.image!!
        val s = blurStrength / 100f
        pushHistory()
        runWork("Blurring the background") {
            val result = Ai.portraitBlur(this@EditorActivity, src, s)
            runOnUiThread { view.image = result; dirty = true; refreshHistoryButtons() }
        }
    }

    private fun applyAdjust() {
        val m = Imaging.adjustMatrix(adj[0], adj[1], adj[2], adj[3], adj[4])
        val sharp = adj[5]
        pushHistory()
        runWork("Adjusting") {
            var result = Imaging.applyMatrix(view.image!!, m)
            if (sharp > 0) result = Imaging.sharpen(result, sharp / 50f)
            runOnUiThread {
                view.image = result; view.previewMatrix = null
                for (i in adj.indices) adj[i] = 0
                dirty = true; refreshHistoryButtons(); showAdjustPanel()
            }
        }
    }

    private fun showFilterPanel() {
        panelTitle("Filter")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        Imaging.filters.forEachIndexed { idx, f ->
            val chip = TextView(this).apply {
                text = f.name
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
                styleChip(idx == filterIdx)
                setOnClickListener {
                    filterIdx = idx
                    view.previewMatrix = if (idx == 0) null else f.matrix
                    showFilterPanel()
                }
            }
            inner.addView(chip)
        }
        scroll.addView(inner); row.addView(scroll); panel.addView(row)
        if (filterIdx > 0) {
            actionRow(rowBtn("Apply filter", true) { applyFilter() })
        }
    }

    private fun applyFilter() {
        val f = Imaging.filters[filterIdx]
        pushHistory()
        runWork("Applying filter") {
            val result = Imaging.applyMatrix(view.image!!, f.matrix)
            runOnUiThread {
                view.image = result; view.previewMatrix = null; filterIdx = 0
                dirty = true; refreshHistoryButtons(); showFilterPanel()
            }
        }
    }

    private fun showCropPanel() {
        panelTitle("Crop", "Drag the frame to move it, drag the gold corner to size it.")
        val ratios = listOf<Triple<String, Float?, Float?>>(
            Triple("Free", null, null), Triple("1:1", 1f, 1f), Triple("4:5", 4f, 5f),
            Triple("3:4", 3f, 4f), Triple("3:2", 3f, 2f), Triple("16:9", 16f, 9f), Triple("9:16", 9f, 16f)
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, rw, rh) in ratios) {
            val ratio = if (rw != null && rh != null) rw / rh else null
            val chip = TextView(this).apply {
                text = label
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
                styleChip(view.cropRatio == ratio)
                setOnClickListener { setCropRatio(ratio); showCropPanel() }
            }
            inner.addView(chip)
        }
        scroll.addView(inner); row.addView(scroll); panel.addView(row)
        actionRow(
            rowBtn("Rotate", false) { rotate90() },
            rowBtn("Flip", false) { flipH() },
            rowBtn("Apply crop", true) { applyCrop() }
        )
    }

    private fun setCropRatio(ratio: Float?) {
        val b = view.image!!; val r = view.cropRect ?: RectF(0f, 0f, b.width.toFloat(), b.height.toFloat())
        view.cropRatio = ratio
        if (ratio != null) {
            var w = r.width(); var h = w / ratio
            if (h > b.height) { h = b.height.toFloat(); w = h * ratio }
            val cx = r.centerX(); val cy = r.centerY()
            var l = (cx - w / 2).coerceIn(0f, b.width - w); var t = (cy - h / 2).coerceIn(0f, b.height - h)
            r.set(l, t, l + w, t + h)
        }
        view.cropRect = r; view.invalidate()
    }

    private fun rotate90() {
        pushHistory()
        runWork("Rotating") {
            val b = view.image!!
            val m = Matrix().apply { postRotate(90f) }
            val rotated = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
            runOnUiThread {
                for (layer in view.layers) {
                    val oldNx = layer.nx; val oldNy = layer.ny
                    layer.nx = 1f - oldNy; layer.ny = oldNx
                    layer.sizeFrac = layer.sizeFrac * b.height / b.width
                }
                for (pl in view.pLayers) {
                    val ncx = b.height - pl.cy; val ncy = pl.cx
                    pl.cx = ncx; pl.cy = ncy; pl.rotation += 90f
                }
                original = original?.let {
                    Bitmap.createBitmap(it, 0, 0, it.width, it.height, m, true)
                }
                view.original = original
                view.image = rotated
                view.cropRect = RectF(0f, 0f, rotated.width.toFloat(), rotated.height.toFloat())
                dirty = true; refreshHistoryButtons()
            }
        }
    }

    private fun flipH() {
        pushHistory()
        runWork("Flipping") {
            val b = view.image!!
            val m = Matrix().apply { postScale(-1f, 1f, b.width / 2f, b.height / 2f) }
            val flipped = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
            runOnUiThread {
                for (layer in view.layers) layer.nx = 1f - layer.nx
                for (pl in view.pLayers) {
                    pl.cx = b.width - pl.cx; pl.rotation = -pl.rotation; pl.flipH = !pl.flipH
                }
                view.image = flipped; dirty = true; refreshHistoryButtons()
            }
        }
    }

    private fun applyCrop() {
        val r = view.cropRect ?: return
        val b = view.image!!
        val l = r.left.toInt().coerceIn(0, b.width - 1); val t = r.top.toInt().coerceIn(0, b.height - 1)
        val w = r.width().toInt().coerceIn(1, b.width - l); val h = r.height().toInt().coerceIn(1, b.height - t)
        pushHistory()
        runWork("Cropping") {
            val cropped = Bitmap.createBitmap(b, l, t, w, h)
            runOnUiThread {
                val kept = mutableListOf<TLayer>()
                for (layer in view.layers) {
                    val px = layer.nx * b.width; val py = layer.ny * b.height
                    val nnx = (px - l) / w; val nny = (py - t) / h
                    if (nnx in -0.1f..1.1f && nny in -0.1f..1.1f) {
                        layer.nx = nnx.coerceIn(0f, 1f); layer.ny = nny.coerceIn(0f, 1f)
                        layer.sizeFrac = layer.sizeFrac * b.height / h
                        kept.add(layer)
                    }
                }
                view.layers.clear(); view.layers.addAll(kept)
                val keptP = mutableListOf<PLayer>()
                for (pl in view.pLayers) {
                    pl.cx -= l; pl.cy -= t
                    if (pl.cx in -w * 0.25f..w * 1.25f && pl.cy in -h * 0.25f..h * 1.25f) keptP.add(pl)
                }
                view.pLayers.clear(); view.pLayers.addAll(keptP)
                view.image = cropped
                view.cropRect = RectF(0f, 0f, cropped.width.toFloat(), cropped.height.toFloat())
                dirty = true; refreshHistoryButtons()
            }
        }
    }

    // ---------- photo layers (PhotoLayers architecture, upgraded) ----------

    private val layerPickReq = 77

    private fun pickLayerPhoto() {
        startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*" }, layerPickReq)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == layerPickReq && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            runWork("Adding layer") {
                val bmp = decodeUri(uri)
                runOnUiThread {
                    if (bmp != null) addPLayer(bmp) else toast("Could not open that photo")
                }
            }
        }
    }

    private fun addPLayer(srcRaw: Bitmap) {
        if (view.pLayers.size >= 12) { toast("Twelve layers is the working limit on a phone"); return }
        val base = view.image ?: return
        pushHistory()
        val src = Imaging.scaled(srcRaw, 1600)
        val scale = if (src.width >= src.height) 0.7f * base.width / src.width
        else 0.7f * base.height / src.height
        val layer = PLayer(
            id = System.nanoTime(), name = "Layer ${view.pLayers.size + 1}",
            bitmap = src, srcBitmap = Imaging.copy(src), alphaMask = null,
            cx = base.width / 2f, cy = base.height / 2f, scale = scale, rotation = 0f
        )
        view.pLayers.add(layer)
        view.selectedPLayer = view.pLayers.lastIndex
        dirty = true
        view.invalidate()
        showLayersPanel()
        refreshLayerStrip()
    }

    private fun showLayersPanel() {
        refreshLayerStrip()
        panelTitle("Layers",
            "Build a photo out of photos: add a layer, cut its background away here, drag it into place, and pull the gold corner to size and turn it. The base photo is the bottom layer; text always stays on top.")
        val layerSec = beginSection("Layer")
        actionRow(rowBtn("Add photo layer", true) { pickLayerPhoto() })
        if (view.pLayers.isEmpty()) {
            view.onStrokeEnd = { }
            return
        }
        // Layer selector: top of the stack first.
        val selScroll = HorizontalScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            isHorizontalScrollBarEnabled = false
        }
        val selRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in view.pLayers.indices.reversed()) {
            val l = view.pLayers[i]
            val chip = TextView(this).apply {
                text = (if (l.visible) "" else "(hidden) ") + l.name
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) }
                styleChip(view.selectedPLayer == i)
                setOnClickListener { view.selectedPLayer = i; view.invalidate(); showLayersPanel() }
            }
            selRow.addView(chip)
        }
        selScroll.addView(selRow)
        layerSec.addView(selScroll)

        val li = view.selectedPLayer
        if (li !in view.pLayers.indices) {
            panel.addView(TextView(this).apply {
                text = "Tap a layer on the photo, or in the row above, to work on it."
                setTextColor(Pal.textSecondary); textSize = 12.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            })
            view.onStrokeEnd = { }
            return
        }
        val layer = view.pLayers[li]

        val brushSec = beginSection("Brush")
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        listOf(0 to "Move", 1 to "Erase", 2 to "Restore").forEach { (m, label) ->
            val chip = TextView(this).apply {
                text = label
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) }
                styleChip(view.layerBrush == m)
                setOnClickListener { view.layerBrush = m; showLayersPanel() }
            }
            modeRow.addView(chip)
        }
        flushRow(modeRow)
        brushSec.addView(modeRow)
        if (view.layerBrush != 0) {
            val imgW = view.image?.width ?: 1000
            brushSec.addView(sliderRow("Brush", 100, ((view.brushRadiusImg / imgW - 0.01f) / 0.11f * 100).toInt().coerceIn(0, 100),
                onLive = { p -> view.brushRadiusImg = imgW * (0.01f + p / 100f * 0.11f); view.invalidate() }))
        }

        val lookSec = beginSection("Look")
        lookSec.addView(sliderRow("Opacity", 255, layer.opacity,
            onLive = { p -> layer.opacity = p; view.invalidate() }, onDone = { dirty = true },
            onStart = { pushHistory() }))
        lookSec.addView(sliderRow("Rotate", 360, (layer.rotation + 180f).toInt().coerceIn(0, 360),
            onLive = { p -> layer.rotation = (p - 180).toFloat(); view.invalidate() }, onDone = { dirty = true },
            fmt = { "${it - 180}°" }, onStart = { pushHistory() }))
        lookSec.addView(sliderRow("Feather edge", 30, layer.feather,
            onLive = {}, onDone = { p -> layer.feather = p; layer.invalidateEff(); view.invalidate(); dirty = true },
            onStart = { pushHistory() }))
        lookSec.addView(sliderRow("Shadow", 100, layer.shadow,
            onLive = { p -> layer.shadow = p; view.invalidate() }, onDone = { dirty = true },
            onStart = { pushHistory() }))
        val colourSec = beginSection("Colour")
        colourSec.addView(sliderRow("Brightness", 200, layer.bright + 100,
            onLive = { p -> layer.bright = p - 100; view.invalidate() }, onDone = { dirty = true },
            fmt = { "${it - 100}" }, onStart = { pushHistory() }))
        colourSec.addView(sliderRow("Contrast", 200, layer.contrast + 100,
            onLive = { p -> layer.contrast = p - 100; view.invalidate() }, onDone = { dirty = true },
            fmt = { "${it - 100}" }, onStart = { pushHistory() }))
        colourSec.addView(sliderRow("Saturation", 200, layer.sat + 100,
            onLive = { p -> layer.sat = p - 100; view.invalidate() }, onDone = { dirty = true },
            fmt = { "${it - 100}" }, onStart = { pushHistory() }))

        beginSection("Cut")
        val aiReady = Pack.has(this, Pack.ISNET)
        actionRow(
            rowBtn("AI cut layer", aiReady) {
                if (aiReady) applyLayerCut(layer, false) else toast("The AI cut arrives with the model pack, on the home screen")
            },
            rowBtn("People cut", false) {
                if (Pack.has(this, Pack.MODNET)) applyLayerCut(layer, true) else toast("People cut is part of the pack; it is not on this phone yet")
            },
            rowBtn("Auto cut", false) { applyLayerCutClassical(layer) }
        )
        beginSection("Arrange")
        actionRow(
            rowBtn(if (layer.flipH) "Unflip" else "Flip", false) { pushHistory(); layer.flipH = !layer.flipH; view.invalidate(); dirty = true; showLayersPanel() },
            rowBtn(if (layer.visible) "Hide" else "Show", false) { pushHistory(); layer.visible = !layer.visible; view.invalidate(); dirty = true; showLayersPanel() },
            rowBtn("Duplicate", false) { duplicatePLayer(li) }
        )
        actionRow(
            rowBtn("Down", false) {
                if (li > 0) { pushHistory(); view.pLayers.removeAt(li); view.pLayers.add(li - 1, layer); view.selectedPLayer = li - 1; view.invalidate(); dirty = true; showLayersPanel() }
            },
            rowBtn("Up", false) {
                if (li < view.pLayers.lastIndex) { pushHistory(); view.pLayers.removeAt(li); view.pLayers.add(li + 1, layer); view.selectedPLayer = li + 1; view.invalidate(); dirty = true; showLayersPanel() }
            },
            rowBtn("Delete", false) {
                AlertDialog.Builder(this)
                    .setMessage("Remove ${layer.name}?")
                    .setPositiveButton("Remove") { _, _ ->
                        pushHistory()
                        view.pLayers.removeAt(li)
                        view.selectedPLayer = min(view.selectedPLayer, view.pLayers.lastIndex)
                        view.invalidate(); dirty = true; showLayersPanel()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        )
        view.onStrokeEnd = { }
    }

    private fun duplicatePLayer(li: Int) {
        pushHistory()
        val l = view.pLayers[li]
        val copy = PLayer(
            id = System.nanoTime(), name = l.name + " copy",
            bitmap = Imaging.copy(l.bitmap), srcBitmap = Imaging.copy(l.srcBitmap),
            alphaMask = l.alphaMask?.let { Imaging.copy(it) },
            cx = l.cx + 40f, cy = l.cy + 40f, scale = l.scale, rotation = l.rotation,
            opacity = l.opacity, visible = l.visible, flipH = l.flipH,
            feather = l.feather, shadow = l.shadow,
            bright = l.bright, contrast = l.contrast, sat = l.sat
        )
        view.pLayers.add(li + 1, copy)
        view.selectedPLayer = li + 1
        view.invalidate(); dirty = true; showLayersPanel()
    }

    private fun applyLayerCut(layer: PLayer, people: Boolean) {
        pushHistory()
        runWork(if (people) "Cutting the layer's people" else "Cutting the layer") {
            val m = if (people) Ai.cutoutPeople(this@EditorActivity, layer.bitmap)
            else Ai.cutoutGeneral(this@EditorActivity, layer.bitmap)
            runOnUiThread {
                Layers.composeCut(layer, m); view.invalidate(); dirty = true
                refreshLayerStrip()
                toast("Background cut from ${layer.name}. Erase and Restore repair it.")
            }
        }
    }

    private fun applyLayerCutClassical(layer: PLayer) {
        pushHistory()
        runWork("Cutting the layer") {
            val m = Imaging.autoCutMask(layer.bitmap, 26)
            runOnUiThread {
                Layers.composeCut(layer, m); view.invalidate(); dirty = true
                refreshLayerStrip()
                toast("Background cut from ${layer.name}. Erase and Restore repair it.")
            }
        }
    }

    private fun showTextPanel() {
        panelTitle("Text", "Add text, then drag it on the photo. Tap a text to select it.")
        actionRow(rowBtn("Add text", true) { askText(null) })
        val sel = view.selectedLayer
        if (sel in view.layers.indices) {
            val layer = view.layers[sel]
            panel.addView(TextView(this).apply {
                text = "Selected: ${layer.text}"; tBody()
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            })
            panel.addView(sliderRow("Size", 100, ((layer.sizeFrac - 0.03f) / 0.22f * 100).toInt().coerceIn(0, 100),
                onLive = { p -> layer.sizeFrac = 0.03f + p / 100f * 0.22f; view.invalidate() },
                onDone = { dirty = true }, onStart = { pushHistory() }))
            val colors = listOf(Color.WHITE, Pal.accentBright, Color.parseColor("#111111"),
                Color.parseColor("#9CC3E5"), Color.parseColor("#E5A0B4"), Pal.maskRed)
            val crow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            }
            for (c in colors) {
                val sw = View(this).apply {
                    background = cardBg(c, if (layer.color == c) Pal.accent else Pal.borderQuiet, 10)
                    layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(8) }
                    setOnClickListener {
                        if (layer.color != c) { pushHistory(); layer.color = c; dirty = true; view.invalidate() }
                        showTextPanel()
                    }
                }
                crow.addView(sw)
            }
            panel.addView(crow)
            actionRow(
                rowBtn("Edit text", false) { askText(sel) },
                rowBtn("Delete text", false) {
                    pushHistory()
                    view.layers.removeAt(sel); view.selectedLayer = -1; dirty = true; view.invalidate(); showTextPanel()
                }
            )
        }
    }

    private fun askText(editIdx: Int?) {
        val input = EditText(this).apply {
            hint = "Your text"
            if (editIdx != null) setText(view.layers[editIdx].text)
            setTextColor(Pal.text); setHintTextColor(Pal.textSecondary)
        }
        AlertDialog.Builder(this)
            .setTitle(if (editIdx == null) "Add text" else "Edit text")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val t = input.text.toString().trim()
                if (t.isEmpty()) return@setPositiveButton
                if (editIdx != null && view.layers[editIdx].text == t) return@setPositiveButton
                pushHistory()
                if (editIdx != null) {
                    view.layers[editIdx].text = t
                } else {
                    view.layers.add(TLayer(t, 0.5f, 0.5f, 0.07f, Color.WHITE))
                    view.selectedLayer = view.layers.lastIndex
                }
                dirty = true; view.invalidate(); showTextPanel()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- history ----------
    // A history step is the WHOLE editor state (base photo + text layers +
    // photo layers), stored as a folder in the drafts layout. Until 1.3.1
    // the history held only the base photo, so Undo and Redo were dead in
    // the Layers workflow, which is where they were reported broken.
    // Steps register synchronously so the buttons light at once; the file
    // writes ride the single executor, and a restore queued on that same
    // executor always runs after the writes it depends on.

    private fun captureState(): Triple<Bitmap, List<TLayer>, List<PLayer>> = Triple(
        Imaging.copy(view.image!!),
        view.layers.map { it.copy() },
        view.pLayers.map { l ->
            PLayer(
                id = l.id, name = l.name,
                bitmap = Imaging.copy(l.bitmap), srcBitmap = Imaging.copy(l.srcBitmap),
                alphaMask = l.alphaMask?.let { Imaging.copy(it) },
                cx = l.cx, cy = l.cy, scale = l.scale, rotation = l.rotation,
                opacity = l.opacity, visible = l.visible, flipH = l.flipH,
                feather = l.feather, shadow = l.shadow,
                bright = l.bright, contrast = l.contrast, sat = l.sat
            )
        }
    )

    private fun pushHistory() {
        if (view.image == null) return
        val state = captureState()
        val dir = File(histDir, "s${System.nanoTime()}").apply { mkdirs() }
        synchronized(undoDirs) {
            undoDirs.add(dir)
            redoDirs.forEach { it.deleteRecursively() }; redoDirs.clear()
        }
        refreshHistoryButtons()
        executor.execute {
            Drafts.saveInto(dir, state.first, state.second, state.third)
            synchronized(undoDirs) {
                while (undoDirs.size > 8) undoDirs.removeAt(0).deleteRecursively()
            }
        }
    }

    private fun restoreState(dir: File) {
        val d = Drafts.Draft(dir.name, dir, 0)
        val w = Drafts.loadWork(d) ?: return
        val tls = Drafts.loadLayers(d)
        val pls = Drafts.loadPlayers(d)
        runOnUiThread {
            view.image = w
            view.layers.clear(); view.layers.addAll(tls)
            view.pLayers.clear(); view.pLayers.addAll(pls)
            view.selectedPLayer = if (pls.isEmpty()) -1 else pls.lastIndex
            view.alphaMask = null
            dirty = true; refreshHistoryButtons()
            view.invalidate()
            if (tool == "cutout") { view.ensureAlphaMask(Imaging.hasTransparency(w)); refreshCutPreview() }
            if (tool == "layers") showLayersPanel()
            if (tool == "text") showTextPanel()
            refreshLayerStrip()
        }
    }

    private fun undo() {
        val target: File?
        synchronized(undoDirs) { target = if (undoDirs.isEmpty()) null else undoDirs.removeAt(undoDirs.lastIndex) }
        if (target == null) return
        val state = captureState()
        val dir = File(histDir, "s${System.nanoTime()}").apply { mkdirs() }
        synchronized(redoDirs) { redoDirs.add(dir) }
        refreshHistoryButtons()
        runWork("Undo") {
            Drafts.saveInto(dir, state.first, state.second, state.third)
            restoreState(target!!)
            target.deleteRecursively()
        }
    }

    private fun redo() {
        val target: File?
        synchronized(redoDirs) { target = if (redoDirs.isEmpty()) null else redoDirs.removeAt(redoDirs.lastIndex) }
        if (target == null) return
        val state = captureState()
        val dir = File(histDir, "s${System.nanoTime()}").apply { mkdirs() }
        synchronized(undoDirs) { undoDirs.add(dir) }
        refreshHistoryButtons()
        runWork("Redo") {
            Drafts.saveInto(dir, state.first, state.second, state.third)
            restoreState(target!!)
            target.deleteRecursively()
        }
    }

    private fun refreshHistoryButtons() {
        val u: Boolean; val r: Boolean
        synchronized(undoDirs) { u = undoDirs.isNotEmpty() }
        synchronized(redoDirs) { r = redoDirs.isNotEmpty() }
        undoBtn.alpha = if (u) 1f else 0.35f
        redoBtn.alpha = if (r) 1f else 0.35f
    }

    // ---------- layer strip ----------

    private fun refreshLayerStrip() {
        if (!::strip.isInitialized) return
        strip.removeAllViews()
        val show = view.pLayers.isNotEmpty() || tool == "layers"
        stripScroll.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        strip.addView(TextView(this).apply {
            text = "+"; textSize = 20f; setTextColor(Pal.accentBright); gravity = Gravity.CENTER
            background = pressBg(Pal.sunken, Pal.border, 10)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(40)).apply { bottomMargin = dp(6) }
            setOnClickListener { if (tool != "layers") selectTool("layers"); pickLayerPhoto() }
        })
        for (i in view.pLayers.indices.reversed()) {
            val l = view.pLayers[i]
            strip.addView(stripItem(l.name, Imaging.scaled(l.eff(), 96), view.selectedPLayer == i, l.visible) {
                if (tool != "layers") selectTool("layers")
                view.selectedPLayer = i; view.invalidate(); showLayersPanel(); refreshLayerStrip()
            })
        }
        view.image?.let { img ->
            strip.addView(stripItem("Base", Imaging.scaled(img, 96), view.selectedPLayer == -1, true) {
                view.selectedPLayer = -1; view.invalidate()
                if (tool == "layers") { showLayersPanel(); refreshLayerStrip() }
            })
        }
    }

    private fun stripItem(label: String, thumb: Bitmap, selected: Boolean, layerVisible: Boolean, onClick: () -> Unit): LinearLayout {
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
            padAll(3, 4, 3, 3)
            background = pressBg(if (selected) Pal.accentSoft else Pal.sunken, if (selected) Pal.accent else Pal.borderQuiet, 10)
            setOnClickListener { onClick() }
        }
        item.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setImageBitmap(thumb); scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = if (layerVisible) 1f else 0.35f
        })
        item.addView(TextView(this).apply {
            text = label; textSize = 8.5f; gravity = Gravity.CENTER
            setTextColor(if (selected) Pal.accentBright else Pal.textSecondary)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) }
        })
        return item
    }

    // ---------- export / drafts / exit ----------

    private fun export() {
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 41)
            toast("Allow storage once, then press Save again")
            return
        }
        runWork("Saving your photo") {
            val flat = view.flatten()
            val png = Imaging.hasTransparency(flat)
            val name = "Candor_${System.currentTimeMillis()}"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, if (png) "$name.png" else "$name.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, if (png) "image/png" else "image/jpeg")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Candor")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            var ok = false
            if (uri != null) {
                ok = try {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        flat.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, if (png) 100 else 95, out)
                    } ?: false
                } catch (e: Exception) { false }
                // A failed write leaves an empty gallery entry behind: take it back.
                if (!ok) try { contentResolver.delete(uri, null, null) } catch (e: Exception) { }
            }
            runOnUiThread {
                if (ok) {
                    AlertDialog.Builder(this)
                        .setTitle("Photo saved")
                        .setMessage("It is in your gallery, in the Candor folder, at full working resolution.")
                        .setPositiveButton("Share") { _, _ ->
                            val share = Intent(Intent.ACTION_SEND).apply {
                                type = if (png) "image/png" else "image/jpeg"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(share, "Share photo"))
                        }
                        .setNegativeButton("Done", null)
                        .show()
                } else toast("Save failed")
            }
        }
    }

    private fun saveDraftNow() {
        val img = view.image ?: return
        val orig = original ?: return
        val layersCopy = view.layers.map { it.copy() }
        val playersCopy = view.pLayers.toList()
        // The id is fixed here, on the UI thread, before the write is queued:
        // when it was assigned only after the write, leaving the editor
        // (exit + onPause) queued two saves with no id and made two drafts.
        val id = draftId ?: System.currentTimeMillis().toString().also { draftId = it }
        executor.execute {
            try {
                Drafts.save(this@EditorActivity, id, img, orig, layersCopy, playersCopy)
            } catch (e: Throwable) { /* draft is best-effort */ }
        }
    }

    private fun exitEditor() {
        if (dirty || draftId == null) {
            saveDraftNow()
            dirty = false
            toast("Draft saved")
        }
        finish()
    }

    override fun onBackPressed() { exitEditor() }

    override fun onPause() {
        super.onPause()
        if (dirty) { saveDraftNow(); dirty = false }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Let queued draft writes finish on their own thread; the history
        // folder is scratch and goes once the queue has drained.
        val dir = histDir
        executor.execute { dir.deleteRecursively() }
        executor.shutdown()
    }

    // ---------- loading ----------

    private fun decodeUri(uri: Uri): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        val maxDim = 4096
        while (max(opts.outWidth, opts.outHeight) / sample > maxDim) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o2) } ?: return null
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                val exif = ExifInterface(input)
                val rot = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
                if (rot != 0f) {
                    val m = Matrix().apply { postRotate(rot) }
                    bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                }
            }
        } catch (e: Exception) { /* orientation is best-effort */ }
        return bmp
    }

    // ---------- helpers ----------

    private fun runWork(label: String, block: () -> Unit) {
        progressLabel.text = label
        progressWrap.visibility = View.VISIBLE
        executor.execute {
            try { block() } catch (e: Throwable) {
                // OutOfMemoryError is an Error, not an Exception: a 4096 px
                // photo through a model can hit it, and uncaught it killed
                // the app and left the overlay up.
                // The full text, in a dialog: a toast cuts the message off
                // exactly where it starts to be useful.
                runOnUiThread {
                    AlertDialog.Builder(this@EditorActivity)
                        .setTitle("$label failed")
                        .setMessage(if (e is OutOfMemoryError) "The phone ran out of memory for this photo. Try a smaller crop, or close other apps." else (e.message ?: e.toString()))
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
            runOnUiThread { progressWrap.visibility = View.GONE }
        }
    }

    private fun toast(s: String) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }
}
