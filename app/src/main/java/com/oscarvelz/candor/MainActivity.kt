package com.oscarvelz.candor

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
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

    private val pickMany = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(4)) { uris ->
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
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        if (::draftsBox.isInitialized) refreshDrafts()
        if (::packBox.isInitialized && !packBusy) refreshPack()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.bg) }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; padAll(18, 22, 18, 24) }

        col.addView(TextView(this).apply {
            text = "CANDOR"; setTextColor(Pal.accentBright); textSize = 30f
            setTypeface(typeface, android.graphics.Typeface.BOLD); letterSpacing = 0.32f
        })
        col.addView(TextView(this).apply {
            text = "Clean photos. No meter, no ads, nothing uploaded."
            tSecondary(); textSize = 14f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) }
        })

        col.addView(sectionLabel("JOBS"))
        val jobs = listOf(
            Triple("Remove", "People, objects, marks", "remove"),
            Triple("Cutout", "Take the background away", "cutout"),
            Triple("Tap select", "Touch what you mean", "tap"),
            Triple("Portrait blur", "Background melts away", "blur"),
            Triple("Layers", "Build with photos", "layers"),
            Triple("Enhance", "Light, colour, sharpness", "adjust"),
            Triple("Filters", "Six house looks", "filter"),
            Triple("Edit photo", "Every tool, one canvas", "view"),
            Triple("Collage", "Two to four photos", "collage")
        )
        var i = 0
        while (i < jobs.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
            }
            row.addView(jobCard(jobs[i]))
            if (i + 1 < jobs.size) row.addView(jobCard(jobs[i + 1])) else {
                row.addView(LinearLayout(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10) })
            }
            col.addView(row)
            i += 2
        }

        col.addView(sectionLabel("AI PACK"))
        packBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(packBox)

        col.addView(sectionLabel("DRAFTS"))
        draftsBox = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(HorizontalScrollView(this).apply {
            addView(draftsBox); isHorizontalScrollBarEnabled = false
        })

        col.addView(TextView(this).apply {
            text = "Candor 1.3.1 · No account, no credits, no subscription.\nEvery photo is processed on this phone."
            tSecondary(); textSize = 12f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(28) }
        })

        scroll.addView(col)
        root.addView(scroll)
        setContentView(root)
        refreshDrafts()
        refreshPack()
    }

    private fun refreshPack() {
        packBox.removeAllViews()
        val ready = Pack.readyCount(this)
        val total = Pack.FILES.size
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Pal.card, Pal.border, 20)
            padAll(14, 14, 14, 14)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        card.addView(TextView(this).apply {
            text = when {
                ready == total -> "The pack is on this phone"
                ready == 0 -> "AI models, downloaded once"
                else -> "Pack incomplete: $ready of $total models"
            }
            tCardTitle()
        })
        packStatus = TextView(this).apply {
            text = when {
                ready == total -> "Cutout, Remove, tap select, upscale and portrait blur run with real models, on this phone. Delete the pack any time; the classical tools keep working."
                ready == 0 -> "129 MB from this app's own GitHub, each file checked by its fingerprint before use. Only models come in; your photos never leave. The app stays small because the pack lives apart and can be deleted."
                else -> "Some models are missing or damaged. Download again to repair; only the missing files are fetched."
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
                text = if (ready == 0) "Download the pack" else "Repair the pack"
                styleGoldButton(); textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) }
                setOnClickListener { downloadPack() }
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
        if (row.childCount > 0) card.addView(row)
        packBox.addView(card)
    }

    private fun downloadPack() {
        if (packBusy) return
        packBusy = true
        packBar?.visibility = android.view.View.VISIBLE
        packStatus?.text = "Starting the download"
        Thread {
            try {
                val ok = Pack.downloadAll(this) { label, _, _, frac ->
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
            topMargin = dp(24); bottomMargin = dp(2)
        }
    }

    private fun jobCard(job: Triple<String, String, String>): LinearLayout {
        val (title, sub, toolId) = job
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(Pal.card, Pal.border, 20)
            padAll(14, 14, 14, 14)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = if (toolId == "cutout" || toolId == "blur" || toolId == "filter" || toolId == "collage") 0 else dp(10)
                if (toolId == "cutout" || toolId == "blur" || toolId == "filter" || toolId == "collage") leftMargin = 0
            }
            addView(TextView(this@MainActivity).apply { text = title; tCardTitle() })
            addView(TextView(this@MainActivity).apply {
                text = sub; tSecondary()
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) }
            })
            setOnClickListener {
                if (toolId == "collage") {
                    pickMany.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } else {
                    pendingTool = toolId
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
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
            })
            return
        }
        for (d in drafts) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg(Pal.card, Pal.borderQuiet, 16)
                layoutParams = LinearLayout.LayoutParams(dp(104), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10) }
            }
            val iv = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(84))
                scaleType = ImageView.ScaleType.CENTER_CROP
                Drafts.thumb(d)?.let { setImageBitmap(it) }
            }
            card.addView(iv)
            card.addView(TextView(this).apply {
                text = android.text.format.DateFormat.format("MMM d, HH:mm", java.util.Date(d.ts)).toString()
                tSecondary(); textSize = 11f; gravity = Gravity.CENTER
                padAll(4, 6, 4, 8)
            })
            card.setOnClickListener {
                startActivity(Intent(this, EditorActivity::class.java).apply {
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
