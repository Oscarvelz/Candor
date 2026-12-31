package com.oscarvelz.candor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

data class TLayer(
    var text: String,
    var nx: Float,          // centre, normalised to image width
    var ny: Float,          // first baseline, normalised to image height
    var sizeFrac: Float,    // text size as a fraction of image height
    var color: Int,
    var font: Int = 0,
    var rotation: Float = 0f,
    var opacity: Int = 255,
    var outline: Int = 0,   // 0..100
    var shadow: Boolean = true,
    var plate: Int = 0      // ground behind the words: 0 none, else a colour
)

/** Text is drawn by one routine, on the screen, in the thumbnails and in the export. */
object Texts {
    class Font(val name: String, val face: Typeface, val spacing: Float = 0f)

    /** The faces every Android phone carries, so a draft looks the same after a move. */
    val fonts: List<Font> by lazy { listOf(
        Font("Bold", Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)),
        Font("Light", Typeface.create("sans-serif-light", Typeface.NORMAL), 0.02f),
        Font("Serif", Typeface.create(Typeface.SERIF, Typeface.NORMAL)),
        Font("Serif bold", Typeface.create(Typeface.SERIF, Typeface.BOLD)),
        Font("Condensed", Typeface.create("sans-serif-condensed", Typeface.BOLD)),
        Font("Wide caps", Typeface.create("sans-serif-medium", Typeface.NORMAL), 0.24f),
        Font("Typewriter", Typeface.MONOSPACE),
        Font("Script", Typeface.create("cursive", Typeface.NORMAL)),
        Font("Casual", Typeface.create("casual", Typeface.NORMAL))
    ) }

    fun paint(t: TLayer, imgH: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        val f = fonts[t.font.coerceIn(0, fonts.lastIndex)]
        textSize = t.sizeFrac * imgH
        typeface = f.face; letterSpacing = f.spacing
        textAlign = Paint.Align.CENTER
        color = t.color; alpha = t.opacity * Color.alpha(t.color) / 255
    }

    private fun lines(t: TLayer) = t.text.split('\n')

    /** The box around the words, before rotation, in image pixels. */
    fun box(t: TLayer, imgW: Int, imgH: Int): RectF {
        val p = paint(t, imgH)
        val ls = lines(t)
        val w = ls.maxOf { p.measureText(it) }
        val x = t.nx * imgW; val y = t.ny * imgH
        return RectF(x - w / 2, y - p.textSize * 0.95f, x + w / 2, y + p.textSize * (0.28f + 1.18f * (ls.size - 1)))
    }

    /** Is an image point on this text, allowing for its rotation and a finger's width? */
    fun hit(t: TLayer, px: Float, py: Float, imgW: Int, imgH: Int, slack: Float): Boolean {
        val b = box(t, imgW, imgH)
        val a = Math.toRadians(-t.rotation.toDouble()); val dx = px - b.centerX(); val dy = py - b.centerY()
        val x = (dx * cos(a) - dy * sin(a)).toFloat() + b.centerX(); val y = (dx * sin(a) + dy * cos(a)).toFloat() + b.centerY()
        b.inset(-slack, -slack)
        return b.contains(x, y)
    }

    fun draw(c: Canvas, t: TLayer, imgW: Int, imgH: Int) {
        val p = paint(t, imgH)
        val s = p.textSize
        val b = box(t, imgW, imgH)
        c.save()
        c.rotate(t.rotation, b.centerX(), b.centerY())
        if (t.plate != 0) {
            val g = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = t.plate; alpha = Color.alpha(t.plate) * t.opacity / 255 }
            c.drawRoundRect(RectF(b.left - s * 0.35f, b.top - s * 0.14f, b.right + s * 0.35f, b.bottom + s * 0.10f), s * 0.16f, s * 0.16f, g)
        } else if (t.shadow) p.setShadowLayer(max(s * 0.05f, 0.5f), 0f, s * 0.02f, (0x99 * t.opacity / 255) shl 24)
        lines(t).forEachIndexed { i, line ->
            val x = t.nx * imgW; val y = t.ny * imgH + i * s * 1.18f
            if (t.outline > 0) {
                val o = Paint(p).apply {
                    clearShadowLayer(); style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND
                    strokeWidth = s * 0.0022f * t.outline
                    val dark = Color.red(t.color) * 0.299f + Color.green(t.color) * 0.587f + Color.blue(t.color) * 0.114f > 128
                    color = if (dark) Color.BLACK else Color.WHITE; alpha = t.opacity
                }
                c.drawText(line, x, y, o)
            }
            c.drawText(line, x, y, p)
        }
        c.restore()
    }
}
