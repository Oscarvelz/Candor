package com.oscarvelz.candor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * All image work is local and classical: color matrices, a pyramid
 * diffusion inpaint, a border flood-fill cutout and an unsharp mask.
 * No model, no network, nothing leaves the phone.
 */
object Imaging {

    fun copy(b: Bitmap): Bitmap = b.copy(Bitmap.Config.ARGB_8888, true)

    fun scaled(b: Bitmap, maxDim: Int): Bitmap {
        val m = max(b.width, b.height)
        if (m <= maxDim) return copy(b)
        val s = maxDim.toFloat() / m
        return Bitmap.createScaledBitmap(b, (b.width * s).toInt().coerceAtLeast(1), (b.height * s).toInt().coerceAtLeast(1), true)
    }

    // ---------- color ----------

    fun applyMatrix(src: Bitmap, m: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val p = Paint().apply { colorFilter = ColorMatrixColorFilter(m) }
        Canvas(out).drawBitmap(src, 0f, 0f, p)
        return out
    }

    /** brightness/contrast/saturation/warmth in -100..100, fade 0..100. */
    fun adjustMatrix(brightness: Int, contrast: Int, saturation: Int, warmth: Int, fade: Int): ColorMatrix {
        val b = brightness * 1.2f                       // -120..120 added
        val c = 1f + contrast / 100f * 0.9f              // 0.1..1.9
        val s = 1f + saturation / 100f                   // 0..2
        val w = warmth / 100f * 18f                      // red/blue shift
        val f = fade / 100f * 38f                        // lift blacks
        val m = ColorMatrix(floatArrayOf(
            c, 0f, 0f, 0f, b + w + f * (1 - c),
            0f, c, 0f, 0f, b + f * (1 - c),
            0f, 0f, c, 0f, b - w + f * (1 - c),
            0f, 0f, 0f, 1f, 0f
        ))
        val sm = ColorMatrix()
        sm.setSaturation(s)
        m.postConcat(sm)
        return m
    }

    data class FilterDef(val name: String, val matrix: ColorMatrix)

    private fun cm(r: FloatArray): ColorMatrix = ColorMatrix(r)

    val filters: List<FilterDef> by lazy {
        listOf(
            FilterDef("Original", ColorMatrix()),
            FilterDef("Vivid", ColorMatrix().apply { setSaturation(1.45f) }),
            FilterDef("Warm", cm(floatArrayOf(
                1.12f, 0f, 0f, 0f, 6f, 0f, 1.02f, 0f, 0f, 0f, 0f, 0f, 0.9f, 0f, -4f, 0f, 0f, 0f, 1f, 0f))),
            FilterDef("Cool", cm(floatArrayOf(
                0.92f, 0f, 0f, 0f, -4f, 0f, 1.0f, 0f, 0f, 0f, 0f, 0f, 1.12f, 0f, 6f, 0f, 0f, 0f, 1f, 0f))),
            FilterDef("Mono", ColorMatrix().apply { setSaturation(0f) }),
            FilterDef("Vintage", ColorMatrix(floatArrayOf(
                0.9f, 0.15f, 0.08f, 0f, 12f,
                0.1f, 0.8f, 0.1f, 0f, 8f,
                0.08f, 0.12f, 0.65f, 0f, 4f,
                0f, 0f, 0f, 1f, 0f)).apply { postConcat(ColorMatrix().apply { setSaturation(0.75f) }) }),
            FilterDef("Soft", ColorMatrix(floatArrayOf(
                1.02f, 0f, 0f, 0f, 14f, 0f, 1.02f, 0f, 0f, 12f, 0f, 0f, 1.02f, 0f, 10f, 0f, 0f, 0f, 1f, 0f))
                .apply { postConcat(ColorMatrix().apply { setSaturation(0.9f) }) })
        )
    }

    /** Unsharp mask: out = src + amount * (src - blurred(src)). amount 0..2. */
    fun sharpen(src: Bitmap, amount: Float): Bitmap {
        if (amount <= 0.01f) return copy(src)
        val small = scaled(src, 512)
        val blur = Bitmap.createScaledBitmap(small, src.width, src.height, true)
        val sp = IntArray(src.width * src.height); src.getPixels(sp, 0, src.width, 0, 0, src.width, src.height)
        val bp = IntArray(src.width * src.height); blur.getPixels(bp, 0, src.width, 0, 0, src.width, src.height)
        for (i in sp.indices) {
            val s = sp[i]; val u = bp[i]
            fun ch(sv: Int, uv: Int): Int = (sv + amount * (sv - uv)).toInt().coerceIn(0, 255)
            sp[i] = Color.argb(Color.alpha(s),
                ch(Color.red(s), Color.red(u)), ch(Color.green(s), Color.green(u)), ch(Color.blue(s), Color.blue(u)))
        }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        out.setPixels(sp, 0, src.width, 0, 0, src.width, src.height)
        return out
    }

    // ---------- inpaint (pyramid diffusion) ----------

    /**
     * Fill the masked region by diffusing the surrounding picture into it,
     * coarse to fine. Best on small and medium marks over fairly even
     * surroundings; large objects over busy detail will smear, by design
     * of the classical method, and the app says so at the tool.
     * maskBmp: white strokes on transparent, same size as src.
     */
    fun inpaint(src: Bitmap, maskBmp: Bitmap): Bitmap {
        val work = scaled(src, 640)
        val mw = work.width; val mh = work.height
        val maskSmall = Bitmap.createScaledBitmap(maskBmp, mw, mh, true)
        val mp = IntArray(mw * mh); maskSmall.getPixels(mp, 0, mw, 0, 0, mw, mh)
        var any = false
        val mask0 = BooleanArray(mw * mh) { i -> (Color.alpha(mp[i]) > 110).also { if (it) any = true } }
        if (!any) return copy(src)
        val sp = IntArray(mw * mh); work.getPixels(sp, 0, mw, 0, 0, mw, mh)

        // Build pyramid levels (nearest sample down, mask = any child).
        data class Level(val w: Int, val h: Int, val px: IntArray, val fixed: BooleanArray)
        val levels = mutableListOf<Level>()
        levels.add(Level(mw, mh, sp.copyOf(), mask0.map { !it }.toBooleanArray()))
        while (levels.size < 6) {
            val top = levels.last()
            if (min(top.w, top.h) <= 24) break
            val w2 = (top.w + 1) / 2; val h2 = (top.h + 1) / 2
            val px2 = IntArray(w2 * h2); val fx2 = BooleanArray(w2 * h2)
            for (y in 0 until h2) for (x in 0 until w2) {
                val sx = min(x * 2, top.w - 1); val sy = min(y * 2, top.h - 1)
                px2[y * w2 + x] = top.px[sy * top.w + sx]
                // parent is a hole if the sampled child is a hole
                fx2[y * w2 + x] = top.fixed[sy * top.w + sx]
            }
            levels.add(Level(w2, h2, px2, fx2))
        }

        fun neighbors(idx: Int, w: Int, h: Int): IntArray {
            val x = idx % w; val y = idx / w
            val list = ArrayList<Int>(4)
            if (x > 0) list.add(idx - 1)
            if (x < w - 1) list.add(idx + 1)
            if (y > 0) list.add(idx - w)
            if (y < h - 1) list.add(idx + w)
            return list.toIntArray()
        }

        // Fill the coarsest level by neighbour propagation.
        val coarse = levels.last()
        run {
            val known = coarse.fixed.copyOf()
            var remaining = known.count { !it }
            var guard = coarse.w * coarse.h + 10
            while (remaining > 0 && guard-- > 0) {
                var changed = false
                for (i in coarse.px.indices) {
                    if (known[i]) continue
                    var r = 0; var g = 0; var b = 0; var n = 0
                    for (j in neighbors(i, coarse.w, coarse.h)) if (known[j]) {
                        r += Color.red(coarse.px[j]); g += Color.green(coarse.px[j]); b += Color.blue(coarse.px[j]); n++
                    }
                    if (n > 0) {
                        coarse.px[i] = Color.rgb(r / n, g / n, b / n)
                        known[i] = true; remaining--; changed = true
                    }
                }
                if (!changed) break
            }
        }

        // Walk back up: seed each finer level from the one below, then relax.
        for (li in levels.size - 2 downTo 0) {
            val fine = levels[li]; val low = levels[li + 1]
            for (y in 0 until fine.h) for (x in 0 until fine.w) {
                val i = y * fine.w + x
                if (!fine.fixed[i]) {
                    val lx = min(x / 2, low.w - 1); val ly = min(y / 2, low.h - 1)
                    fine.px[i] = low.px[ly * low.w + lx]
                }
            }
            val tmp = fine.px.copyOf()
            repeat(28) {
                for (y in 0 until fine.h) for (x in 0 until fine.w) {
                    val i = y * fine.w + x
                    if (fine.fixed[i]) continue
                    var r = 0; var g = 0; var b = 0; var n = 0
                    for (j in neighbors(i, fine.w, fine.h)) {
                        r += Color.red(fine.px[j]); g += Color.green(fine.px[j]); b += Color.blue(fine.px[j]); n++
                    }
                    if (n > 0) tmp[i] = Color.rgb(r / n, g / n, b / n)
                }
                System.arraycopy(tmp, 0, fine.px, 0, tmp.size)
            }
        }

        val filledSmall = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888)
        filledSmall.setPixels(levels[0].px, 0, mw, 0, 0, mw, mh)
        val filledFull = Bitmap.createScaledBitmap(filledSmall, src.width, src.height, true)

        // Feather the mask edge: shrink-blur the mask, use it as alpha.
        val feather = Bitmap.createScaledBitmap(
            Bitmap.createScaledBitmap(maskBmp, max(1, src.width / 24), max(1, src.height / 24), true),
            src.width, src.height, true)
        val fp = IntArray(src.width * src.height); feather.getPixels(fp, 0, src.width, 0, 0, src.width, src.height)
        val ffp = IntArray(src.width * src.height); filledFull.getPixels(ffp, 0, src.width, 0, 0, src.width, src.height)
        val op = IntArray(src.width * src.height); src.getPixels(op, 0, src.width, 0, 0, src.width, src.height)
        for (i in op.indices) {
            val a = Color.alpha(fp[i]) / 255f
            if (a <= 0f) continue
            val s = op[i]; val t = ffp[i]
            fun mix(sv: Int, tv: Int): Int = (sv + (tv - sv) * a).toInt().coerceIn(0, 255)
            op[i] = Color.argb(Color.alpha(s), mix(Color.red(s), Color.red(t)), mix(Color.green(s), Color.green(t)), mix(Color.blue(s), Color.blue(t)))
        }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        out.setPixels(op, 0, src.width, 0, 0, src.width, src.height)
        return out
    }

    // ---------- cutout ----------

    /**
     * Border flood fill: the background is whatever touches the edges and
     * stays within [tolerance] of the average edge colour. Returns a mask
     * bitmap (white = keep, black = cut) at full size.
     */
    fun autoCutMask(src: Bitmap, tolerance: Int): Bitmap {
        val work = scaled(src, 1000)
        val w = work.width; val h = work.height
        val px = IntArray(w * h); work.getPixels(px, 0, w, 0, 0, w, h)
        var rSum = 0L; var gSum = 0L; var bSum = 0L; var n = 0
        fun sample(i: Int) { rSum += Color.red(px[i]); gSum += Color.green(px[i]); bSum += Color.blue(px[i]); n++ }
        for (x in 0 until w) { sample(x); sample((h - 1) * w + x) }
        for (y in 0 until h) { sample(y * w); sample(y * w + w - 1) }
        val br = (rSum / n).toInt(); val bg = (gSum / n).toInt(); val bb = (bSum / n).toInt()
        val thr = tolerance / 100.0 * 300.0
        fun near(c: Int): Boolean {
            val dr = Color.red(c) - br; val dg = Color.green(c) - bg; val db = Color.blue(c) - bb
            return sqrt((dr * dr + dg * dg + db * db).toDouble()) < thr
        }
        val cut = BooleanArray(w * h)
        val stack = ArrayDeque<Int>()
        fun push(i: Int) { if (!cut[i] && near(px[i])) { cut[i] = true; stack.addLast(i) } }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (stack.isNotEmpty()) {
            val i = stack.removeLast()
            val x = i % w; val y = i / w
            if (x > 0) push(i - 1)
            if (x < w - 1) push(i + 1)
            if (y > 0) push(i - w)
            if (y < h - 1) push(i + w)
        }
        val mp = IntArray(w * h) { i -> if (cut[i]) Color.BLACK else Color.WHITE }
        val small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        small.setPixels(mp, 0, w, 0, 0, w, h)
        return Bitmap.createScaledBitmap(small, src.width, src.height, true)
    }

    /** out alpha = src alpha * mask luminance. */
    fun applyAlphaMask(src: Bitmap, mask: Bitmap): Bitmap {
        val m = if (mask.width == src.width && mask.height == src.height) mask
        else Bitmap.createScaledBitmap(mask, src.width, src.height, true)
        val sp = IntArray(src.width * src.height); src.getPixels(sp, 0, src.width, 0, 0, src.width, src.height)
        val mp = IntArray(src.width * src.height); m.getPixels(mp, 0, src.width, 0, 0, src.width, src.height)
        for (i in sp.indices) {
            val lum = (Color.red(mp[i]) + Color.green(mp[i]) + Color.blue(mp[i])) / 3
            val a = Color.alpha(sp[i]) * lum / 255
            sp[i] = Color.argb(a, Color.red(sp[i]), Color.green(sp[i]), Color.blue(sp[i]))
        }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        out.setPixels(sp, 0, src.width, 0, 0, src.width, src.height)
        return out
    }

    fun alphaFromBitmap(src: Bitmap): Bitmap {
        val px = IntArray(src.width * src.height); src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        for (i in px.indices) { val a = Color.alpha(px[i]); px[i] = Color.rgb(a, a, a) }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, src.width, 0, 0, src.width, src.height)
        return out
    }

    fun hasTransparency(b: Bitmap): Boolean {
        val s = scaled(b, 128)
        val px = IntArray(s.width * s.height); s.getPixels(px, 0, s.width, 0, 0, s.width, s.height)
        return px.any { Color.alpha(it) < 250 }
    }
}
