package com.oscarvelz.candor

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Home is a row of jobs, not an editor: pick the job, pick the photo,
 * land inside that tool. Drafts live below and survive.
 */
class MainActivity : ComponentActivity() {

    private var pendingTool = "view"
    private lateinit var draftsBox: LinearLayout
    private lateinit var packBox: LinearLayout
    private var packStatus: TextView? = null
    private var packBar: android.widget.ProgressBar? = null
    private var packBusy = false

    private val pickSingle = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            startActivity(Intent(this, EditorActivity::class.java).apply {
                putExtra(EditorActivity.EXTRA_URI, uri.toString())
                putExtra(EditorActivity.EXTRA_TOOL, pendingTool)
            })
        }
    }

    private val pickBatch = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(BatchActivity.MAX)) { uris ->
        if (uris.isNotEmpty()) startActivity(Intent(this, BatchActivity::class.java).apply {
            putExtra(BatchActivity.EXTRA_URIS, uris.map { it.toString() }.toTypedArray())
        })
    }

    private val pickMany = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(CollageActivity.MAX)) { uris ->
        if (uris.size >= 2) {
            startActivity(Intent(this, CollageActivity::class.java).apply {
                putExtra(CollageActivity.EXTRA_URIS, uris.map { it.toString() }.toTypedArray())
            })
        } else if (uris.size == 1) {
            Toast.makeText(this, "A collage needs at least two photos", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dressWindow()
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        if (::draftsBox.isInitialized) refreshDrafts()
        if (::packBox.isInitialized && !packBusy) refreshPack()
    }

    private fun full(topDp: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(topDp) }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.bg) }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isVerticalScrollBarEnabled = false
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(20, 28, 20, 28) }

        // Masthead: the wordmark in the serif voice, a gold hairline, one line of promise.
        col.addView(TextView(this).apply { text = "EDITOR"; tSection() })
        col.addView(TextView(this).apply {
            text = "Candor"; tDisplay(40f)
            layoutParams = full(2)
        })
        col.addView(View(this).apply {
            setBackgroundColor(Pal.accent)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(1)).apply { topMargin = dp(10) }
        })
        col.addView(TextView(this).apply {
            text = "Clean photos. No meter, no ads, nothing uploaded."
            tSecondary(); textSize = 14f
            layoutParams = full(12)
        })

        // The one wide card: every tool on one canvas.
        col.addView(featureCard())

        col.addView(sectionLabel("JOBS"))
        val jobs = listOf(
            Job("Looks", "Film, cinema, portrait, mono", "looks", R.drawable.ic_tool_filter),
            Job("Adjust", "Light, curves, color mixer", "adjust", R.drawable.ic_tool_adjust),
            Job("Layers", "Blend, mask, build", "layers", R.drawable.ic_tool_layers),
            Job("Batch", "One edit, many photos", "batch", R.drawable.ic_tool_batch),
            Job("Collage", "Up to twelve photos", "collage", R.drawable.ic_tool_collage),
            Job("Remove", "People, objects, marks", "remove", R.drawable.ic_tool_remove),
            Job("Cutout", "Take the background away", "cutout", R.drawable.ic_tool_cutout),
            Job("Mask", "Light only this part", "mask", R.drawable.ic_tool_mask),
            Job("Portrait blur", "Background melts away", "blur", R.drawable.ic_tool_blur),
            Job("Enhance", "Less noise, more size", "enlarge", R.drawable.ic_tool_enlarge)
        )
        // A true two-column grid: the gap belongs to the left cell only,
        // so every row lines up whatever the job order is.
        for (r in jobs.indices step 2) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; layoutParams = full(10) }
            row.addView(jobCard(jobs[r], left = true))
            if (r + 1 < jobs.size) row.addView(jobCard(jobs[r + 1], left = false))
            else row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            col.addView(row)
        }

        col.addView(sectionLabel("AI PACK"))
        packBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(packBox)

        col.addView(sectionLabel("DRAFTS"))
        draftsBox = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(HorizontalScrollView(this).apply {
            addView(draftsBox); isHorizontalScrollBarEnabled = false
            layoutParams = full(10)
        })

        col.addView(TextView(this).apply {
            text = "Candor 1.4.0 · No account, no subscription."
            setTextColor(Pal.textDisabled); textSize = 12f; typeface = Type.ui
            layoutParams = full(32)
        })

        scroll.addView(col)
        root.addView(scroll)
        setContentView(root)
        refreshDrafts()
        refreshPack()
    }

    private data class Job(val title: String, val sub: String, val tool: String, val icon: Int)

    private fun iconBadge(icon: Int, sizeDp: Int = 40): ImageView = ImageView(this).apply {
        setImageDrawable(resources.getDrawable(icon, theme))
        setColorFilter(Pal.accentBright)
        background = cardBg(Pal.accentSoft, Pal.border, 12)
        padAll(9, 9, 9, 9)
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    private fun featureCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = pressBg(Pal.raised, Pal.border, 22)
        padAll(16, 16, 14, 16)
        layoutParams = full(24)
        addView(iconBadge(R.drawable.ic_tool_view, 46))
        val txt = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(14) }
        }
        txt.addView(TextView(this@MainActivity).apply { text = "Edit a photo"; tPanelTitle(); textSize = 19f })
        txt.addView(TextView(this@MainActivity).apply { text = "Every tool, one canvas"; tSecondary(); layoutParams = full(2) })
        addView(txt)
        addView(ImageView(this@MainActivity).apply {
            setImageDrawable(resources.getDrawable(R.drawable.ic_chevron, theme))
            setColorFilter(Pal.accent)
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        setOnClickListener {
            pendingTool = "view"
            pickSingle.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }

    private fun refreshPack() {
        packBox.removeAllViews()
        val ready = Pack.readyCount(this)
        val total = Pack.FILES.size
        val more = Pack.allReady(this, Pack.BEST)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Pal.card, if (ready == total) Pal.borderQuiet else Pal.border, 20)
            padAll(16, 16, 16, 16)
            layoutParams = full(10)
        }
        card.addView(TextView(this).apply {
            text = when {
                ready == total -> if (more) "The full pack is on this phone" else "The pack is on this phone"
                ready == 0 -> "AI models, downloaded once"
                else -> "New engines for the pack"
            }
            tCardTitle()
        })
        packStatus = TextView(this).apply {
            text = when {
                ready == total && more -> "Cutout, Noise and Enlarge use their strongest engines. Each of them also has a Quick choice."
                ready == total -> "Select, Cutout, Remove, Blur, Noise and Enlarge run on this phone. Best quality adds slower, stronger engines for Cutout, Noise and Enlarge."
                ready == 0 -> "${Pack.missing(this@MainActivity, Pack.FILES)} MB from this app's own GitHub, each file checked by its fingerprint before use. The pack lives apart from the app and can be deleted."
                else -> "$ready of $total engines are here. Only what is missing is fetched, ${Pack.missing(this@MainActivity, Pack.FILES)} MB; until then the tools without their engine stay closed."
            }
            tSecondary()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) }
        }
        card.addView(packStatus!!)
        packBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progress = 0; visibility = android.view.View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(Pal.accent)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        card.addView(packBar!!)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        if (ready < total) {
            row.addView(TextView(this).apply {
                text = if (ready == 0) "Download the pack" else "Download what is missing"
                styleGoldButton(); textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) }
                setOnClickListener { downloadPack(Pack.FILES) }
            })
        }
        if (ready == total && !more) {
            row.addView(TextView(this).apply {
                text = "Add best quality, ${Pack.missing(this@MainActivity, Pack.BEST)} MB"
                styleGoldButton(); textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.7f).apply { rightMargin = dp(8) }
                setOnClickListener { downloadPack(Pack.BEST) }
            })
        }
        if (ready > 0) {
            row.addView(TextView(this).apply {
                text = "Delete pack"
                styleGhostButton(); textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Delete the AI pack?")
                        .setMessage("The models leave this phone. The classical tools keep working, and you can download the pack again whenever you want.")
                        .setPositiveButton("Delete") { _, _ -> Pack.deleteAll(this@MainActivity); refreshPack() }
                        .setNegativeButton("Keep", null)
                        .show()
                }
            })
        }
        flushRow(row)
        if (row.childCount > 0) card.addView(row)
        packBox.addView(card)
    }

    private fun downloadPack(set: List<ModelFile>) {
        if (packBusy) return
        packBusy = true
        packBar?.visibility = android.view.View.VISIBLE
        packStatus?.text = "Starting the download"
        Thread {
            try {
                var lastPost = 0L
                val ok = Pack.download(this, set) { label, done, total, frac ->
                    // One UI update every 120 ms at most; the reader calls this every 64 KB.
                    val now = System.currentTimeMillis()
                    if (now - lastPost < 120 && done < total) return@download
                    lastPost = now
                    runOnUiThread {
                        packBar?.progress = (frac * 1000).toInt()
                        packStatus?.text = "Downloading: $label"
                    }
                }
                runOnUiThread {
                    packBusy = false
                    refreshPack()
                    Toast.makeText(this, if (ok) "AI pack ready" else "Pack still incomplete", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    packBusy = false
                    refreshPack()
                    Toast.makeText(this, "Download failed: ${e.message ?: "network"}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun sectionLabel(t: String): TextView = TextView(this).apply {
        text = t; tSection()
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(30)
        }
    }

    private fun jobCard(job: Job, left: Boolean): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pressBg(Pal.card, Pal.borderQuiet, 20)
            padAll(14, 14, 14, 16)
            minimumHeight = dp(132)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                if (left) rightMargin = dp(10)
            }
            addView(iconBadge(job.icon))
            addView(TextView(this@MainActivity).apply { text = job.title; tCardTitle(); layoutParams = full(14) })
            addView(TextView(this@MainActivity).apply { text = job.sub; tSecondary(); textSize = 12.5f; layoutParams = full(2) })
            setOnClickListener {
                if (job.tool == "batch") {
                    pickBatch.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } else if (job.tool == "collage") {
                    pickMany.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } else {
                    pendingTool = job.tool
                    pickSingle.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
            }
        }
    }

    private fun refreshDrafts() {
        draftsBox.removeAllViews()
        val drafts = Drafts.list(this)
        if (drafts.isEmpty()) {
            draftsBox.addView(TextView(this).apply {
                text = "Nothing in progress. A photo you start will wait for you here."
                tSecondary()
                background = cardBg(Pal.sunken, Pal.borderQuiet, 16)
                padAll(14, 14, 14, 14)
                layoutParams = LinearLayout.LayoutParams(resources.displayMetrics.widthPixels - dp(40), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            return
        }
        for (d in drafts) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = pressBg(Pal.card, Pal.borderQuiet, 16)
                padAll(5, 5, 5, 0)
                layoutParams = LinearLayout.LayoutParams(dp(112), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) }
            }
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(96))
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = cardBg(Pal.bgDeep, Pal.borderQuiet, 12)
                clipToOutline = true
                Drafts.thumb(d)?.let { setImageBitmap(it) }
            }
            card.addView(iv)
            card.addView(TextView(this).apply {
                text = android.text.format.DateFormat.format("MMM d, HH:mm", java.util.Date(d.ts)).toString()
                tSecondary(); textSize = 11f; gravity = Gravity.CENTER
                padAll(4, 7, 4, 9)
            })
            card.setOnClickListener {
                if (d.isCollage) startActivity(Intent(this, CollageActivity::class.java).putExtra(CollageActivity.EXTRA_DRAFT, d.id))
                else startActivity(Intent(this, EditorActivity::class.java).apply {
                    putExtra(EditorActivity.EXTRA_DRAFT, d.id)
                    putExtra(EditorActivity.EXTRA_TOOL, "view")
                })
            }
            card.setOnLongClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Delete this draft?")
                    .setPositiveButton("Delete") { _, _ -> Drafts.delete(d); refreshDrafts() }
                    .setNegativeButton("Keep", null)
                    .show()
                true
            }
            draftsBox.addView(card)
        }
    }
}
