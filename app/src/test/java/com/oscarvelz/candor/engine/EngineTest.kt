package com.oscarvelz.candor.engine

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** The image maths, checked against its own definition and against brute force. No phone needed. */
class EngineTest {
    private fun rgb(r: Int, g: Int, b: Int, a: Int = 255) = (a shl 24) or (r shl 16) or (g shl 8) or b
    private fun ch(c: Int, k: Int) = (c ushr (16 - 8 * k)) and 255

    /** A made-up scene with sky, ground, edges, colour and fine grain. */
    private fun scene(w: Int, h: Int, seed: Int = 1): IntArray {
        var s = seed
        fun rnd(n: Int): Int { s = s * 1103515245 + 12345; return ((s ushr 16) and 0x7FFF) % n }
        return IntArray(w * h) { val x = it % w; val y = it / w; val n = rnd(13) - 6
            val c = if (y < h / 2) intArrayOf(120 + y * 90 / h, 160 + y * 80 / h, 215) else if ((x / 9 + y / 9) % 2 == 0) intArrayOf(70, 105, 50) else intArrayOf(150, 120, 80)
            if ((x - w / 2) * (x - w / 2) + (y - h / 2) * (y - h / 2) < h * h / 25) { c[0] = 225; c[1] = 170; c[2] = 140 }
            rgb((c[0] + n).coerceIn(0, 255), (c[1] + n).coerceIn(0, 255), (c[2] + n).coerceIn(0, 255)) }
    }
    private fun place(w: Int, h: Int, y: Int = 0) = Place(0f, y / h.toFloat(), 1f / w, 1f / h, 1f, w / h.toFloat(), max(w, h))

    // ---------- colour table ----------

    @Test fun neutralTableChangesNothing() {
        val lut = Lut.bake(Grade())
        val px = IntArray(256 * 64) { rgb(it % 256, (it * 7) % 256, (it * 31) % 256) }
        val out = px.copyOf(); lut.apply(out, 256, 0, 64)
        assertArrayEquals(px, out)
    }

    @Test fun tableStaysCloseToTheExactMaths() {
        // 31 looks, 1331 colours each, all three channels.
        var worst = 0f; var sum = 0.0; var n = 0; var who = ""
        for (l in Looks.all) {
            val e = Lut.Eval(l.grade); val lut = Lut.bake(l.grade); val s = FloatArray(3)
            for (r in 0..250 step 25) for (g in 0..250 step 25) for (b in 0..250 step 25) {
                val o = floatArrayOf(r / 255f, g / 255f, b / 255f); e.run(o, s)
                val p = intArrayOf(rgb(r, g, b)); lut.apply(p, 1, 0, 1)
                for (k in 0..2) { val d = abs(ch(p[0], k) - o[k].coerceIn(0f, 1f) * 255f); sum += d; n++; if (d > worst) { worst = d; who = l.name } }
            }
        }
        println("table vs exact: mean ${"%.3f".format(sum / n)} levels, worst ${"%.1f".format(worst)} ($who), $n samples")
        assertTrue("mean ${sum / n}", sum / n < 0.6)
    }

    @Test fun greyStaysGreyUnderEveryNeutralSlider() {
        for (p in listOf(P.EXPOSURE, P.CONTRAST, P.WHITES, P.BLACKS, P.FADE, P.VIBRANCE, P.SATURATION)) for (v in listOf(p.min, p.max)) {
            val px = IntArray(256) { rgb(it, it, it) }; Lut.bake(Grade.of(p to v)).apply(px, 256, 0, 1)
            for (c in px) assertTrue("${p.label} $v tints grey: ${Integer.toHexString(c)}", max(ch(c, 0), max(ch(c, 1), ch(c, 2))) - min(ch(c, 0), min(ch(c, 1), ch(c, 2))) <= 2)
        }
    }

    @Test fun toneNeverReversesOrder() {
        // A brighter grey must not come out darker, whatever the light sliders say.
        for (p in listOf(P.EXPOSURE, P.CONTRAST, P.WHITES, P.BLACKS, P.FADE)) for (v in listOf(-100, -60, -25, 25, 60, 100)) {
            if (v < p.min) continue
            val e = Lut.Eval(Grade.of(p to v)); val s = FloatArray(3); var last = -1f
            for (i in 0..400) { val o = floatArrayOf(i / 400f, i / 400f, i / 400f); e.run(o, s); assertTrue("${p.label} $v at $i", o[1] >= last - 1e-4f); last = o[1] }
        }
    }

    @Test fun saturationZeroIsMono() {
        val px = scene(64, 64); Lut.bake(Grade.of(P.SATURATION to -100)).apply(px, 64, 0, 64)
        for (c in px) assertTrue(abs(ch(c, 0) - ch(c, 1)) <= 2 && abs(ch(c, 1) - ch(c, 2)) <= 2)
    }

    @Test fun curveIsMonotoneAndPassesItsPoints() {
        val pts = listOf(Grade.Pt(0f, 0f), Grade.Pt(0.2f, 0.05f), Grade.Pt(0.25f, 0.6f), Grade.Pt(0.8f, 0.62f), Grade.Pt(1f, 1f))
        val t = Grade.curveTable(pts, 1001)
        for (i in 1 until t.size) assertTrue(t[i] >= t[i - 1] - 1e-6f)
        for (p in pts) assertEquals(p.y, t[(p.x * 1000).toInt()], 0.004f)
    }

    @Test fun cubeFilesAreReadAndBadOnesRefused() {
        val n = 5
        val body = StringBuilder("TITLE \"x\"\n# note\nLUT_3D_SIZE $n\n")
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) body.append("${b / 4f} ${g / 4f} ${r / 4f}\n") // swaps red and blue
        val c = CubeLut.parse("swap", body.toString())
        val px = intArrayOf(rgb(200, 90, 20)); Lut.bake(Grade().apply { cube = c }).apply(px, 1, 0, 1)
        assertEquals(20f, ch(px[0], 0).toFloat(), 1f); assertEquals(90f, ch(px[0], 1).toFloat(), 1f); assertEquals(200f, ch(px[0], 2).toFloat(), 1f)
        for (bad in listOf("", "hello", "LUT_3D_SIZE 5\n0 0 0\n", "LUT_1D_SIZE 4\n0 0 0", "LUT_3D_SIZE 900\n", "LUT_3D_SIZE 2\n" + "0 0 x\n".repeat(8)))
            try { CubeLut.parse("bad", bad); fail("accepted: $bad") } catch (e: IllegalArgumentException) { }
    }

    // ---------- develop ----------

    @Test fun stripsMatchTheWholePicture() {
        // The export works in strips and the screen in one piece. Both must give the same pixels.
        val w = 420; val h = 700; val src = scene(w, h)
        val g = Grade.of(P.EXPOSURE to 20, P.SHADOWS to 40, P.HIGHLIGHTS to -40, P.CLARITY to 40, P.TEXTURE to 30, P.SHARPEN to 60, P.DENOISE to 40,
            P.VIGNETTE to -40, P.GRAIN to 30, P.GLOW to 30, P.HALATION to 40, P.DEHAZE to 30)
        val sur = Surround.measure(src, w, h, g)
        val whole = src.copyOf(); Develop.run(whole, w, h, g, sur, place(w, h))
        val m = (Develop.margin(g, place(w, h)) + 7) / 8 * 8
        val out = IntArray(w * h); var y = 0
        while (y < h) { val n = min(160, h - y); val a = max(0, y - m); val b = min(h, y + n + m)
            val p = src.copyOfRange(a * w, b * w); Develop.run(p, w, b - a, g, sur, place(w, h, a)); System.arraycopy(p, (y - a) * w, out, y * w, n * w); y += n }
        var diff = 0; var many = 0
        for (i in out.indices) { var d = 0; for (k in 0..2) d = max(d, abs(ch(out[i], k) - ch(whole[i], k))); diff = max(diff, d); if (d > 0) many++ }
        println("strips vs whole: $many of ${w * h} pixels differ, by at most $diff of 255")
        // Running sums start at a different row in each strip, so a rare pixel rounds the other way
        // (measured: spread evenly over all rows). A seam would be a row where many differ at once.
        val worstRow = (0 until h).maxOf { r -> (0 until w).count { out[r * w + it] != whole[r * w + it] } }
        assertTrue("$many pixels differ, by up to $diff, $worstRow in one row", diff <= 1 && many < w * h / 1000 && worstRow < w / 50)
    }

    @Test fun shadowsLiftDarkAndLeaveBright() {
        val w = 256; val h = 128; val px = IntArray(w * h) { if (it % w < 128) rgb(40, 40, 40) else rgb(225, 225, 225) }
        val g = Grade.of(P.SHADOWS to 80); Develop.run(px, w, h, g, Surround.measure(px, w, h, g), place(w, h))
        assertTrue(ch(px[h / 2 * w + 30], 0) > 60); assertTrue(abs(ch(px[h / 2 * w + 220], 0) - 225) <= 3)
        // No halo: the bright side stays flat right up to the edge.
        for (x in 132..250) assertTrue("halo at $x", abs(ch(px[h / 2 * w + x], 0) - 225) <= 8)
    }

    @Test fun noiseReductionLowersNoiseAndKeepsEdges() {
        val w = 300; val h = 300; var s = 5
        val px = IntArray(w * h) { s = s * 1103515245 + 12345; val n = ((s ushr 16) and 31) - 15; val v = (if (it % w < 150) 80 else 180) + n; rgb(v, v, v) }
        fun dev(p: IntArray): Double { var a = 0.0; var b = 0.0; var c = 0; for (y in 50..250) for (x in 30..110) { val v = ch(p[y * w + x], 0).toDouble(); a += v; b += v * v; c++ }; return sqrt(b / c - (a / c) * (a / c)) }
        val before = dev(px); Develop.run(px, w, h, Grade.of(P.DENOISE to 80), null, place(w, h))
        println("noise: ${"%.1f".format(before)} -> ${"%.1f".format(dev(px))}")
        assertTrue(dev(px) < before * 0.45)
        var l = 0; var r = 0; for (y in 50..250) { l += ch(px[y * w + 140], 0); r += ch(px[y * w + 160], 0) }; assertTrue((r - l) / 201 > 90)
    }

    @Test fun oneCoreAndAllCoresAgree() {
        val src = scene(500, 333); val g = Looks.byId("harbor")!!.grade; val s = Surround.measure(src, 500, 333, g)
        val a = src.copyOf(); Develop.run(a, 500, 333, g, s, place(500, 333))
        Par.limit = 1; val b = src.copyOf(); try { Develop.run(b, 500, 333, g, s, place(500, 333)) } finally { Par.limit = 0 }
        assertArrayEquals(a, b)
    }

    @Test fun everyLookIsItsOwn() {
        val src = scene(160, 120); val seen = HashMap<Int, String>()
        assertEquals("ids repeat", Looks.all.size, Looks.all.map { it.id }.toSet().size)
        assertTrue(Looks.all.all { it.family in Looks.families })
        for (l in Looks.all) { val p = src.copyOf(); Develop.run(p, 160, 120, l.grade, Surround.measure(src, 160, 120, l.grade), place(160, 120))
            assertFalse("${l.name} does nothing", p.contentEquals(src)); assertNull("${l.name} repeats another", seen.put(p.contentHashCode(), l.name)) }
        println("${Looks.all.size} looks, all different")
    }

    @Test fun anUneditedPixelReturnsExactly() {
        // All 16.7 million colours, through the working picture and back.
        val row = IntArray(65536)
        for (hi in 0..255) { for (i in row.indices) row[i] = (255 shl 24) or (hi shl 16) or i; val o = Px.of(row, 256, 256).pack(y0 = hi); assertTrue("colour block $hi", o.contentEquals(row)) }
        val clear = IntArray(256 * 256) { ((it ushr 8) shl 24) or ((it and 255) * 0x010101) }; assertTrue(Px.of(clear, 256, 256).pack().contentEquals(clear))
    }

    @Test fun straighteningAndSizingKeepDetail() {
        // Turned 7 degrees and back in one go each: compare with the plain filter 1.4.0 used.
        val w = 300; val h = 300; val src = scene(w, h); val s = Px.of(src, w, h)
        fun turn(p: Px, deg: Double, plain: Boolean): Px { val c = Math.cos(Math.toRadians(deg)).toFloat(); val k = Math.sin(Math.toRadians(deg)).toFloat(); val o = Px(w, h)
            val m = floatArrayOf(c, -k, 150f - 150f * c + 150f * k, k, c, 150f - 150f * k - 150f * c)
            if (!plain) Warp.cubic(p, 0, 0, w, h, m, o, 0, 0) else for (y in 0 until h) for (x in 0 until w) { val u = m[0] * (x + .5f) + m[1] * (y + .5f) + m[2] - .5f; val v = m[3] * (x + .5f) + m[4] * (y + .5f) + m[5] - .5f
                val a = Math.floor(u.toDouble()).toInt().coerceIn(0, w - 2); val b = Math.floor(v.toDouble()).toInt().coerceIn(0, h - 2); val fx = (u - a).coerceIn(0f, 1f); val fy = (v - b).coerceIn(0f, 1f); val i = y * w + x; o.a[i] = 1f
                for ((q, z) in listOf(p.r to o.r, p.g to o.g, p.b to o.b)) z[i] = (q[b * w + a] * (1 - fx) + q[b * w + a + 1] * fx) * (1 - fy) + (q[(b + 1) * w + a] * (1 - fx) + q[(b + 1) * w + a + 1] * fx) * fy }
            return o }
        fun off(o: Px): Double { var e = 0.0; var n = 0; for (y in 60 until 240) for (x in 60 until 240) { val i = y * w + x; e += abs(o.g[i] - s.g[i]); n++ }; return e / n * 255 }
        val plain = off(turn(turn(s, 7.0, true), -7.0, true)); val now = off(turn(turn(s, 7.0, false), -7.0, false)); println("turned 7 degrees and back: off by ${"%.2f".format(plain)} levels with the plain filter, ${"%.2f".format(now)} now")
        assertTrue(now < plain * 0.8)
        val same = Px(w, h); Warp.cubic(s, 0, 0, w, h, floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f), same, 0, 0); assertTrue("no turn, no change", same.pack().contentEquals(src))
        // A pattern finer than the small size can hold must average to grey, not shimmer.
        val fine = IntArray(800 * 600) { val v = if ((it % 800 + it / 800) % 2 == 0) 0 else 255; rgb(v, v, v) }; val f = Px.of(fine, 800, 600); var lo = 1f; var hi = 0f; var got = 0
        Warp.resize(800, 600, 200, 150, { a, b -> Px.of(fine.copyOfRange(a * 800, b * 800), 800, b - a) }) { p, _ -> got += p.h; for (y in 0 until p.h) for (x in 4 until 196) { lo = min(lo, p.g[y * 200 + x]); hi = max(hi, p.g[y * 200 + x]) } }
        assertEquals(150, got); assertTrue("$lo to $hi", lo > 0.45f && hi < 0.55f)
    }

    @Test fun halfFloatsGoThereAndBack() {
        for (h in 0..0x7BFF) assertEquals(h, Half.to(Half.of(h.toShort())).toInt())
        assertEquals(0.5f, Half.of(Half.to(0.5f)), 0f); assertEquals(0.123f, Half.of(Half.to(0.123f)), 0.0001f); assertEquals(-2f, Half.of(Half.to(-2f)), 0f)
    }

    @Test fun manyEditsLoseNothingOnTheWay() {
        // Six steps that undo each other. In eight bits each one rounds; in the working picture none does.
        val w = 1024; val h = 32; val src = IntArray(w * h) { val v = 60 + (it % w) / 8; rgb(v, v, v) }
        val there = listOf(Grade.Pt(0f, 0f), Grade.Pt(1f, 0.35f)); val stretch = listOf(Grade.Pt(0f, 0f), Grade.Pt(0.35f, 1f))
        val down = Grade().apply { curves[0] = there }; val up = Grade().apply { curves[0] = stretch }
        val eight = src.copyOf(); val full = Px.of(src, w, h)
        repeat(3) { for (g in listOf(down, up)) { Develop.run(eight, w, h, g, null, place(w, h)); Develop.run(full, g, null, place(w, h)) } }
        val out = full.pack(); fun off(p: IntArray) = p.indices.sumOf { abs(ch(p[it], 1) - ch(src[it], 1)).toDouble() } / p.size
        val a = off(eight); val b = off(out); println("six edits that cancel out: off by ${"%.3f".format(a)} levels when rounded each time, ${"%.3f".format(b)} now")
        assertTrue(b < 0.12 && a > b * 4)
    }

    // ---------- blend ----------

    @Test fun blendModesMatchTheirFormula() {
        val vals = intArrayOf(0, 1, 40, 64, 127, 128, 191, 200, 254, 255); var n = 0
        for (m in Mode.values().filter { it.byChannel }) for (b in vals) for (s in vals) {
            val d = Px.of(intArrayOf(rgb(b, b, b)), 1, 1); Blend.over(d, Px.of(intArrayOf(rgb(s, s, s)), 1, 1), m, 255)
            assertEquals("${m.label} $b $s", Blend.channel(m, b / 255f, s / 255f).coerceIn(0f, 1f), d.g[0], 1e-5f); n++
        }
        // Known values from the W3C compositing formulas.
        fun one(m: Mode, b: Int, s: Int): Int { val d = Px.of(intArrayOf(rgb(b, b, b)), 1, 1); Blend.over(d, Px.of(intArrayOf(rgb(s, s, s)), 1, 1), m, 255); return Math.round(d.r[0] * 255) }
        assertEquals(50, one(Mode.MULTIPLY, 100, 128)); assertEquals(178, one(Mode.SCREEN, 100, 128)); assertEquals(255, one(Mode.ADD, 200, 200)); assertEquals(60, one(Mode.DIFFERENCE, 100, 160))
        println("$n blend pairs checked")
    }

    @Test fun colourModesKeepWhatTheyPromise() {
        fun lum(c: Int) = (ch(c, 0) * 77 + ch(c, 1) * 151 + ch(c, 2) * 28) shr 8
        for (b in intArrayOf(rgb(120, 90, 60), rgb(30, 140, 200), rgb(128, 128, 128))) for (s in intArrayOf(rgb(200, 40, 90), rgb(60, 180, 70))) {
            for (m in listOf(Mode.HUE, Mode.SATURATION, Mode.COLOR)) { val d = intArrayOf(b); Blend.over(d, intArrayOf(s), 1, 1, m, 255); assertTrue("${m.label}", abs(lum(d[0]) - lum(b)) <= 3) }
            val d = intArrayOf(b); Blend.over(d, intArrayOf(s), 1, 1, Mode.LUMINOSITY, 255); assertTrue(abs(lum(d[0]) - lum(s)) <= 3)
        }
    }

    @Test fun alphaIsRespected() {
        val d = intArrayOf(0, rgb(10, 20, 30), rgb(10, 20, 30, 128)); val s = intArrayOf(rgb(200, 100, 50, 128), 0, rgb(200, 100, 50, 128))
        val o = d.copyOf(); Blend.over(o, s, 3, 1, Mode.MULTIPLY, 255)
        assertEquals("over nothing the plain colour shows", s[0], o[0]); assertEquals("an empty source changes nothing", d[1], o[1]); assertEquals(192, o[2] ushr 24, 1)
        val c = d.copyOf(); Blend.over(c, s, 3, 1, Mode.NORMAL, 255, atop = true); assertEquals("a clipped layer never adds area", 0, c[0]); assertEquals(128, c[2] ushr 24)
    }
    private fun assertEquals(a: Int, b: Int, tol: Int) = assertTrue("$a vs $b", abs(a - b) <= tol)

    // ---------- masks, fill, blur ----------

    @Test fun distanceMatchesBruteForce() {
        val w = 61; val h = 47; var s = 9; val solid = BooleanArray(w * h) { s = s * 1103515245 + 12345; ((s ushr 16) and 63) == 0 }
        val d = Matte.distance(solid, w, h)
        for (y in 0 until h) for (x in 0 until w) { var best = Float.MAX_VALUE
            for (i in solid.indices) if (solid[i]) { val dx = x - i % w; val dy = y - i / w; best = min(best, sqrt((dx * dx + dy * dy).toFloat())) }
            assertEquals(best, d[y * w + x], 0.01f) }
    }

    @Test fun fillReplacesOnlyTheHoleAndContinuesThePattern() {
        val w = 200; val h = 160
        val px = IntArray(w * h) { if ((it / w / 8) % 2 == 0) rgb(200, 180, 150) else rgb(90, 70, 50) }        // stripes
        val hole = BooleanArray(w * h) { val x = it % w; val y = it / w; x in 80..125 && y in 60..100 }
        val dirty = px.copyOf(); for (i in hole.indices) if (hole[i]) dirty[i] = rgb(255, 0, 0)
        val out = Fill.fill(dirty, w, h, hole)
        var err = 0L; var n = 0
        for (i in px.indices) if (hole[i]) { err += abs(ch(out[i], 0) - ch(px[i], 0)); n++ } else assertEquals(px[i], out[i])
        println("stripe fill: mean error ${err / n} of 255 over $n missing pixels")
        assertTrue("mean error ${err / n}", err / n < 25)
        assertTrue("red leaked in", out.indices.none { hole[it] && ch(out[it], 0) - ch(out[it], 2) > 120 })
    }

    @Test fun refineFollowsTheEdgeOfThePhoto() {
        // A mask that is 6 px off must land on the real edge.
        val w = 200; val h = 120; val px = IntArray(w * h) { if (it % w < 100) rgb(40, 60, 40) else rgb(210, 190, 170) }
        val m = FloatArray(w * h) { val x = it % w; ((x - 86) / 28f).coerceIn(0f, 1f) }
        val o = Matte.refine(px, w, h, m, 9f)
        val row = 60 * w; assertTrue("inside ${o[row + 104]}", o[row + 104] > 0.8f); assertTrue("outside ${o[row + 95]}", o[row + 95] < 0.2f)
    }

    @Test fun lensLeavesTheSubjectAlone() {
        val w = 160; val h = 120; val px = scene(w, h); val near = FloatArray(w * h) { if (it % w in 50..110) 1f else 0f }
        val o = Lens.blur(px, w, h, near, 9f)
        for (y in 0 until h) for (x in 50..110) assertEquals(px[y * w + x], o[y * w + x])
        assertFalse(o.contentEquals(px))
    }

    // ---------- collage ----------

    @Test fun everyLayoutFillsItsPage() {
        var n = 0
        for (k in 2..12) { val ls = Mosaic.layouts(k); assertTrue("$k photos: ${ls.size}", ls.size >= 4)
            for (l in ls) for (shape in listOf(1f, 0.5625f, 1.7777f)) { val c = Mosaic.parse(l); assertEquals(l, k, c.count); assertEquals(l, c.toString())
                val w = 1000f * shape; val h = 1000f; val b = Mosaic.boxes(c, w, h, 10f, 20f); assertEquals(k, b.size)
                for (q in b) { assertTrue(q.w > 0 && q.h > 0 && q.l >= 19.9f && q.t >= 19.9f && q.r <= w - 19.9f && q.b <= h - 19.9f) }
                for (i in b.indices) for (j in i + 1 until b.size) assertTrue("$l overlaps", b[i].r <= b[j].l + .01f || b[j].r <= b[i].l + .01f || b[i].b <= b[j].t + .01f || b[j].b <= b[i].t + .01f)
                // With no gaps the boxes cover the page exactly.
                assertEquals(w * h, Mosaic.boxes(c, w, h, 0f, 0f).sumOf { (it.w * it.h).toDouble() }.toFloat(), w * h * 1e-4f); n++ } }
        println("$n layout and page pairs checked; layouts per count: " + (2..12).joinToString { "$it:${Mosaic.layouts(it).size}" })
    }

    @Test fun dividersMoveAndStop() {
        val c = Mosaic.parse("r(1 c(1 1))"); val s = Mosaic.seams(c, 1000f, 1000f, 10f, 10f); assertEquals(2, s.size)
        val b0 = Mosaic.boxes(c, 1000f, 1000f, 10f, 10f)[0].w; Mosaic.drag(s[0], 100f, 10f, 60f); assertEquals(b0 + 100, Mosaic.boxes(c, 1000f, 1000f, 10f, 10f)[0].w, 0.5f)
        Mosaic.drag(Mosaic.seams(c, 1000f, 1000f, 10f, 10f)[0], 5000f, 10f, 60f); assertEquals(60f, Mosaic.boxes(c, 1000f, 1000f, 10f, 10f)[1].w, 0.5f)
    }

    @Test fun arrangeCropsLessThanTheOrderGiven() {
        val photos = listOf(0.66f, 1.5f, 1.5f, 0.66f, 1f, 1.77f); var a = 0f; var b = 0f
        for (l in Mosaic.layouts(6)) { val x = Mosaic.boxes(Mosaic.parse(l), 1000f, 1000f, 10f, 10f); val o = Mosaic.arrange(photos, x); assertEquals(6, o.toSet().size)
            for (i in 0..5) { a += Mosaic.loss(photos[i], x[i].w / x[i].h); b += Mosaic.loss(photos[o[i]], x[i].w / x[i].h) } }
        println("crop loss as given ${"%.2f".format(a)}, arranged ${"%.2f".format(b)}"); assertTrue(b < a)
    }

    @Test fun autoLiftsADarkPhotoAndCalmsABrightOne() {
        assertTrue(Auto.of(IntArray(1000) { val v = it * 90 / 1000; rgb(v, v, v) })[P.EXPOSURE] > 5)
        assertTrue(Auto.of(IntArray(1000) { val v = 180 + it * 75 / 1000; rgb(v, v, v) })[P.EXPOSURE] < 0)
    }

    @Test fun focusGoesToTheDetailAndEdgesHaveNoSharpLine() {
        // A detailed square at depth 0.5 in front of a plain far wall; plain near ground in front. The depth slides over 12 px.
        val w = 240; val h = 160; val r = java.util.Random(2); val y = FloatArray(w * h); val d = FloatArray(w * h)
        for (yy in 0 until h) for (x in 0 until w) { val i = yy * w + x; val inside = x in 80..160 && yy in 40..110
            y[i] = if (inside) r.nextFloat() else 0.6f; d[i] = if (yy > 130) 1f else if (inside) 0.5f else 0f }
        assertEquals(0.5f, Lens.focus(d, y, w, h), 0.06f)
        // At the size photos are measured (1280 px) an edge slides over about 20 px.
        val W = 1280; val H = 40; val slide = FloatArray(W * H) { ((it % W - 600) / 20f).coerceIn(0f, 1f) }
        val step = Lens.steps(slide, W, H)
        fun mid(a: FloatArray) = a.count { it in 0.35f..0.65f } / H
        println("pixels of an edge left in the focus band: ${mid(slide)} before, ${mid(step)} after")
        assertTrue(mid(slide) >= 6 && mid(step) <= 3)
        val gentle = FloatArray(w * h) { (it % w) / 239f }; val same = Lens.steps(gentle, w, h)
        for (i in gentle.indices) assertEquals(gentle[i], same[i], 1e-4f)
    }

    // ---------- the JPEG writer ----------

    /** Every size, down to one pixel; read back by a reader that is not ours. */
    @Test fun jpegKeepsColorDetail() {
        // The desktop Java reader, reached by name: Android's own library, which this compiles against, has none.
        val read = Class.forName("javax.imageio.ImageIO").getMethod("read", java.io.InputStream::class.java)
        fun back(w: Int, h: Int, q: Int, p: (Int, Int) -> Int): Pair<IntArray, Int> { val o = java.io.ByteArrayOutputStream(); Jpeg.write(w, h, q, o) { y, r -> for (x in 0 until w) r[x] = p(x, y) }
            val i = read.invoke(null, java.io.ByteArrayInputStream(o.toByteArray())); val c = Class.forName("java.awt.image.BufferedImage"); assertEquals(w, c.getMethod("getWidth").invoke(i)); assertEquals(h, c.getMethod("getHeight").invoke(i))
            val t = Integer.TYPE; return (c.getMethod("getRGB", t, t, t, t, IntArray::class.java, t, t).invoke(i, 0, 0, w, h, null, 0, w) as IntArray) to o.size() }
        fun err(w: Int, h: Int, i: IntArray, p: (Int, Int) -> Int): Double { var s = 0L; for (y in 0 until h) for (x in 0 until w) { val a = p(x, y); val b = i[y * w + x]; for (k in intArrayOf(16, 8, 0)) s += Math.abs(((a shr k) and 255) - ((b shr k) and 255)) }; return s / (3.0 * w * h) }
        for ((w, h) in listOf(1 to 1, 7 to 9, 8 to 8, 17 to 300, 640 to 427)) { val r = java.util.Random(3); val n = IntArray(w * h) { r.nextInt(1 shl 24) }; val p = { x: Int, y: Int -> n[y * w + x] }; val e = err(w, h, back(w, h, 100, p).first, p); assertTrue("noise at 100, $w x $h: $e", e < 1.0) }
        val lines = { x: Int, _: Int -> if (x % 2 == 0) 0xC83C3C else 0x3C3CC8 }
        for (q in listOf(50, 95, 100)) { val (i, size) = back(400, 400, q, lines); println("jpeg $q, one-pixel red and blue lines: average error ${"%.2f".format(err(400, 400, i, lines))} levels, $size bytes") ; if (q >= 95) assertTrue(err(400, 400, i, lines) < 3) }
    }

    // ---------- masks ----------

    private fun cover(s: MaskSet, w: Int, h: Int, p: Px? = null, k: Float = 1f) = FloatArray((w * k).toInt() * (h * k).toInt()).also { s.fill(it, (w * k).toInt(), (h * k).toInt(), floatArrayOf(1 / k, 0f, 0f, 0f, 1 / k, 0f), w.toFloat(), h.toFloat(), p) }

    @Test fun maskPiecesJoin() {
        val w = 200; val h = 100; val left = Part(By.LINEAR, p = floatArrayOf(0.5f, 0f, 0.5001f, 0f)); val round = Part(By.RADIAL, p = floatArrayOf(0.5f, 0.25f, 0.2f, 0.1f, 0f, 0.01f))
        fun n(s: MaskSet) = cover(s, w, h).sumOf { it.toDouble() }
        val ellipse = Math.PI * 40 * 20
        assertEquals(10000.0, n(MaskSet(listOf(left))), 110.0); assertEquals(ellipse, n(MaskSet(listOf(round))), 25.0)
        assertEquals(10000 + ellipse / 2, n(MaskSet(listOf(left, round))), 130.0)
        assertEquals(10000 - ellipse / 2, n(MaskSet(listOf(left, round.with(join = Join.SUBTRACT)))), 130.0)
        assertEquals(ellipse / 2, n(MaskSet(listOf(left, round.with(join = Join.INTERSECT)))), 40.0)
        assertEquals(20000 - ellipse, n(MaskSet(listOf(round), invert = true)), 25.0); assertEquals(20000 - ellipse, n(MaskSet(listOf(round.with(invert = true)))), 25.0)
        // The same mask at half and three times the size covers the same share.
        for (k in listOf(0.5f, 3f)) assertEquals(ellipse, cover(MaskSet(listOf(round)), w, h, k = k).sumOf { it.toDouble() } / (k * k), 40.0)
    }

    @Test fun brushFollowsPressureAndSharesTiles() {
        val p0 = Plate(1000, 600); val s = Stroker(p0, 0.8f, false)
        for (x in 100..900 step 10) s.to(x.toFloat(), 300f, 4f + 26f * (x - 100) / 800f, 1f)
        val p = s.plate(); fun wide(x: Int) = (0 until 600).count { p.at(x, it) > 127 }
        println("pen line pressed harder and harder: ${wide(150)}, ${wide(500)}, ${wide(850)} px wide"); assertTrue(wide(150) in 7..15); assertTrue(wide(850) in 45..58); assertTrue(p0.isEmpty)
        // Going over the same place within one stroke does not pile up; a second stroke does.
        val a = Stroker(p0, 0.5f, false); repeat(5) { a.to(200f, 200f, 30f, 0.4f); a.to(260f, 200f, 30f, 0.4f) }; val q = a.plate(); assertEquals(102, q.at(230, 200))
        val b = Stroker(q, 0.5f, false); b.to(230f, 200f, 30f, 0.4f); assertEquals(163, b.plate().at(230, 200))
        val e = Stroker(q, 0.5f, true); e.to(230f, 200f, 30f, 1f); assertEquals(0, e.plate().at(230, 200)); assertEquals(102, q.at(230, 200))
        // Eighty strokes in the history.
        var t = p0; var own = 0L; val r = java.util.Random(2); val seen = java.util.IdentityHashMap<ByteArray, Boolean>()
        repeat(80) { val k = Stroker(t, 0.6f, false); var x = r.nextInt(1000).toFloat(); var y = r.nextInt(600).toFloat(); repeat(30) { x += r.nextInt(21) - 10; y += r.nextInt(21) - 10; k.to(x, y, 18f, 1f) }; t = k.plate(); t.tiles.forEach { if (it != null && seen.put(it, true) == null) own += it.size } }
        println("80 brush strokes in the history: ${own / 1024} KB, against ${80L * 1000 * 600 * 4 / 1024} KB with whole pictures"); assertTrue(own < 80L * 1000 * 600 / 5)
        val back = Plate.of(1000, 600) { y, o -> t.line(y, o) }; for (y in 0 until 600 step 7) for (x in 0 until 1000 step 3) assertEquals(t.at(x, y), back.at(x, y))
    }

    @Test fun edgeBrushStaysOnItsSide() {
        // A dark roof with a saw edge against a sky with its own gradient and noise. The brush wanders over the edge.
        val w = 600; val h = 400; val r = java.util.Random(5); fun roof(x: Int) = 200 + abs(x % 60 - 30)
        val px = IntArray(w * h) { val x = it % w; val y = it / w; val n = r.nextInt(17) - 8; if (y > roof(x)) (0xFF shl 24) or ((96 + n) shl 16) or ((60 + n) shl 8) or (44 + n) else { val v = 150 + y / 4 + n; (0xFF shl 24) or ((v - 30) shl 16) or ((v + 10) shl 8) or min(255, v + 60) } }
        val g = Guide.of(px, w, h); fun paint(gd: Guide?): Pair<Int, Int> { val s = Stroker(Plate(w, h), 0.8f, false, gd); for (x in 40..560 step 6) s.to(x.toFloat(), 252f + 6 * Math.sin(x / 20.0).toFloat(), 45f, 1f); val p = s.plate(); var wrong = 0; var hole = 0
            for (x in 60 until 540) for (y in 0 until h) { if (y < roof(x) - 1 && p.at(x, y) > 127) wrong++; if (y > roof(x) + 1 && y < 270 && p.at(x, y) < 128) hole++ }; return wrong to hole }
        val plain = paint(null); val edge = paint(g); println("brush over a saw edge: ${plain.first} px spilled into the sky plain, ${edge.first} with edges on (${edge.second} px missed on the roof)")
        assertTrue(edge.first < plain.first / 20)
    }

    @Test fun rangesReadThePhoto() {
        val w = 256; val h = 60; val px = Px.of(IntArray(w * h) { val x = it % w; val y = it / w; if (y < 30) (0xFF shl 24) or (x * 0x010101) else if (x < 128) 0xFFC83C3C.toInt() else 0xFF3C3CC8.toInt() }, w, h)
        val a = cover(MaskSet(listOf(Part(By.LIGHT, p = floatArrayOf(0.5f, 0.75f, 0.1f)))), w, h, px); assertEquals(1f, a[160], 1e-3f); assertEquals(0f, a[80], 1e-3f); assertEquals(0f, a[230], 1e-3f); assertTrue(a[118] in 0.3f..0.95f)
        val o = FloatArray(3); Guide.lab(200 / 255f, 60 / 255f, 60 / 255f, o); val c = cover(MaskSet(listOf(Part(By.COLOR, p = floatArrayOf(0.2f, o[0], o[1], o[2])))), w, h, px)
        assertEquals(1f, c[40 * w + 50], 1e-3f); assertEquals(0f, c[40 * w + 200], 1e-3f); assertEquals(0f, c[10 * w + 100], 1e-3f)
    }

    /** Branches and leaves before a sky with clouds. The model's answer is imitated by the truth at 256 px. */
    @Test fun edgesFollowLeaves() {
        val w = 900; val h = 600; val r = java.util.Random(11); val k = 3; val big = java.util.BitSet(w * k * h * k)
        fun dot(x: Double, y: Double, q: Double) { for (yy in max(0, (y - q).toInt())..min(h * k - 1, (y + q).toInt())) for (xx in max(0, (x - q).toInt())..min(w * k - 1, (x + q).toInt())) if ((xx - x) * (xx - x) + (yy - y) * (yy - y) <= q * q) big.set(yy * w * k + xx) }
        fun branch(x: Double, y: Double, a: Double, l: Double, q: Double, n: Int) { val x2 = x + Math.cos(a) * l; val y2 = y + Math.sin(a) * l; val s = l.toInt() + 1; for (i in 0..s) dot(x + (x2 - x) * i / s, y + (y2 - y) * i / s, q)
            if (n == 0) { repeat(7) { dot(x2 + r.nextGaussian() * l * .8, y2 + r.nextGaussian() * l * .8, k * (1.5 + r.nextDouble() * 2.5)) }; return }
            repeat(2 + r.nextInt(2)) { branch(x2, y2, a + r.nextDouble() * 1.3 - .65, l * (.68 + .18 * r.nextDouble()), max(1.0, q * .66), n - 1) } }
        for (i in 0..2) branch(w * k * (.2 + .3 * i), h * k.toDouble(), -Math.PI / 2, h * k * .2, k * 4.0, 6)
        val truth = FloatArray(w * h) { var c = 0; for (y in 0 until k) for (x in 0 until k) if (big[(it / w * k + y) * w * k + it % w * k + x]) c++; 1f - c / (k * k).toFloat() }
        val cloud = FloatArray(w * h) { r.nextGaussian().toFloat() }; Planes.gauss(cloud, w, h, 40f); val leaf = FloatArray(w * h) { r.nextGaussian().toFloat() }; Planes.gauss(leaf, w, h, 1.3f)
        val px = IntArray(w * h) { val c = (cloud[it] * 40f + .4f).coerceIn(0f, 1f); val a = truth[it]; fun v(s: Float, f: Float) = (a * s + (1 - a) * (f + leaf[it] * 90) + r.nextGaussian().toFloat() * 2.5f).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (v(90 + 130 * c, 48f) shl 16) or (v(140 + 90 * c, 58f) shl 8) or v(205 + 35 * c, 30f) }
        val q = 256; val small = FloatArray(q * q) { val y0 = it / q * h / q; val y1 = max(y0 + 1, (it / q + 1) * h / q); val x0 = it % q * w / q; val x1 = max(x0 + 1, (it % q + 1) * w / q); var s = 0f; for (y in y0 until y1) for (x in x0 until x1) s += truth[y * w + x]; s / ((y1 - y0) * (x1 - x0)) }
        val sm = Planes.Sampler(q, q); val up = FloatArray(w * h); for (y in 0 until h) { sm.row((y + .5f) / h); for (x in 0 until w) { sm.col((x + .5f) / w); up[y * w + x] = sm.at(small) } }
        val near = FloatArray(w * h) { if (truth[it] < .5f) 1f else 0f }; Planes.gauss(near, w, h, 4f); val on = near.indices.filter { near[it] > .02f && near[it] < .98f }
        fun off(m: FloatArray) = on.sumOf { abs(m[it] - truth[it]).toDouble() } / on.size * 255
        val a = Matte.refine(px, w, h, up); val b = Matte.between(px, w, h, a)
        println("leaves before a sky, average edge error of 255: model's answer ${"%.1f".format(off(up))}, redrawn by color ${"%.1f".format(off(a))}, and between sky and leaf ${"%.1f".format(off(b))}")
        assertTrue(off(a) < off(up) * .75); assertTrue(off(b) < off(a))
        // Specks go, the thing stays.
        val m = FloatArray(200 * 100); for (y in 20 until 80) for (x in 30 until 120) m[y * 200 + x] = 1f; m[5 * 200 + 190] = 1f; m[50 * 200 + 60] = 0f; Matte.tidy(m, 200, 100); assertEquals(60 * 90f, m.sum(), 0f)
    }

    @Test fun quickLabIsTrue() { val r = java.util.Random(1); val a = FloatArray(3); val b = FloatArray(3); var w = 0f
        repeat(200000) { val x = r.nextFloat(); val y = r.nextFloat(); val z = r.nextFloat() * (if (it % 3 == 0) .05f else 1f); Guide.lab(x, y, z, a); b[0] = Col.toLin(x); b[1] = Col.toLin(y); b[2] = Col.toLin(z); Col.linToLab(b); for (k in 0..2) w = max(w, abs(a[k] - b[k])) }
        println("quick color reading, worst error ${"%.5f".format(w)}"); assertTrue(w < 0.002f) }

    @Test fun thingsStandExactly() {
        val f = listOf(Placing.frame(100f, 50f, 60f, 20f, 0f), Placing.frame(300f, 200f, 60f, 20f, 90f), Placing.frame(520f, 90f, 100f, 100f, 45f)); assertEquals(290f, f[1].l, 1e-3f); assertEquals(170f, f[1].t, 1e-3f); assertEquals(141.42f, f[2].w, .01f)
        fun after(d: List<Pair<Float, Float>>) = f.mapIndexed { i, x -> Frame4(x.l + d[i].first, x.t + d[i].second, x.r + d[i].first, x.b + d[i].second) }
        val all = f.reduce { a, b -> a.and(b) }
        for (s in Placing.Side.values()) { val g = after(Placing.align(f, all, s)); val v = g.map { when (s) { Placing.Side.LEFT -> it.l; Placing.Side.MIDDLE -> it.cx; Placing.Side.RIGHT -> it.r; Placing.Side.TOP -> it.t; Placing.Side.CENTER -> it.cy; Placing.Side.BOTTOM -> it.b } }; assertEquals(v[0], v[1], 1e-2f); assertEquals(v[1], v[2], 1e-2f) }
        val h = after(Placing.spread(f, true)); assertEquals(h[1].l - h[0].r, h[2].l - h[1].r, 1e-2f); assertEquals(f[0].l, h[0].l, 1e-3f); assertEquals(f[2].r, h[2].r, 1e-2f)
        assertEquals(-3f to 100f, Placing.catch(floatArrayOf(103f, 150f, 210f), floatArrayOf(0f, 100f, 204f), 7f)); assertNull(Placing.catch(floatArrayOf(50f), floatArrayOf(100f), 7f))
    }

    private fun one(g: Grade, r: Int, gg: Int, b: Int): IntArray { val o = floatArrayOf(r / 255f, gg / 255f, b / 255f); Lut.Eval(g).run(o, FloatArray(3)); return IntArray(3) { (o[it] * 255 + .5f).toInt() } }

    @Test fun deeperColor() {
        // A picked red moves; gray, blue and even orange nearby stay close to where they were.
        val o = FloatArray(3); Guide.lab(200 / 255f, 40 / 255f, 40 / 255f, o); val red = Grade.Spot(o[0], hypot(o[1], o[2]), ((Math.toDegrees(atan2(o[2], o[1]).toDouble()) + 360) % 360).toFloat(), 20f, hue = 60f)
        val g = Grade().apply { spots = listOf(red) }; val a = one(g, 200, 40, 40); println("picked red 200,40,40 becomes ${a.toList()}, a neighbor orange 210,130,50 becomes ${one(g, 210, 130, 50).toList()}")
        assertTrue(a[1] > 60); for (c in listOf(intArrayOf(128, 128, 128), intArrayOf(40, 60, 200), intArrayOf(210, 130, 50))) { val x = one(g, c[0], c[1], c[2]); for (k in 0..2) assertTrue("${c.toList()} to ${x.toList()}", abs(x[k] - c[k]) <= 1) }
        val m = one(Grade.of(P.MONO to 100), 200, 90, 30); assertTrue(m.max() - m.min() <= 1)
        // Light of the shadows alone.
        val sh = Grade.of(P.SH_LUM to 60); val d = one(sh, 50, 50, 50)[0] - 50; val l = one(sh, 215, 215, 215)[0] - 215; println("shadow light 60: gray 50 by $d, gray 215 by $l"); assertTrue(d > 8 && l <= 2); for (k in listOf(0, 255)) assertEquals(k, one(Grade.of(P.ALL_LUM to 100), k, k, k)[0])
        var last = -1; for (k in 0..255) { val v = one(Grade.of(P.SH_LUM to 100, P.HI_LUM to -100, P.BLENDING to 0), k, k, k)[0]; assertTrue("light turns back at $k", v >= last - 1); last = v }
    }

    @Test fun aLookTakesOnlyWhatWasChosen() {
        val g = Grade.of(P.EXPOSURE to 20, P.TEMP to 10, P.GRAIN to 30, P.GRAIN_SIZE to 70, P.SH_SAT to 20).apply { mix[3] = 40f; spots = listOf(Grade.Spot(.5f, .1f, 20f, sat = 30f)) }
        assertEquals(setOf(Share.LIGHT, Share.COLOR, Share.MIXER, Share.GRADING, Share.EFFECTS), g.used())
        val e = g.only(setOf(Share.EFFECTS, Share.MIXER)); assertEquals(30f, e[P.GRAIN], 0f); assertEquals(70f, e[P.GRAIN_SIZE], 0f); assertEquals(0f, e[P.EXPOSURE], 0f); assertEquals(1, e.spots.size); assertEquals(40f, e.mix[3], 0f); assertEquals(g, g.only(Share.values().toSet()))
        assertTrue(Grade.of(P.GRAIN_SIZE to 80, P.VIG_MID to 10, P.BLENDING to 90).isNeutral); assertEquals(70f, g.scaled(.5f)[P.GRAIN_SIZE], 0f)
    }

    @Test fun aLampLightsWhatFacesIt() {
        // A ball on a wall, the lamp to its left and in front.
        val w = 300; val h = 200; val near = FloatArray(w * h) { val x = it % w - 150f; val y = it / w - 100f; val d = 1600f - x * x - y * y; if (d > 0) 0.2f + kotlin.math.sqrt(d) / 150f else 0.2f }
        val r = Relief.of(near, w, h); val a = r.light(floatArrayOf(60f / 300, 100f / 300, .3f, .7f, 1f)); fun v(x: Int, y: Int) = a[y * w + x]
        println("lamp on the left: ball's left ${v(125, 100)}, its right ${v(178, 100)}, wall in its shadow ${v(205, 100)}, wall above ${v(205, 40)}"); assertTrue(v(125, 100) > 2.5f * v(178, 100)); assertTrue(v(205, 40) > 2f * v(205, 100)); assertTrue(a.all { it in 0f..1f })
        val open = r.light(floatArrayOf(60f / 300, 100f / 300, .3f, .7f, 0f)); assertTrue(open[100 * w + 205] > v(205, 100) * 2)
        val p = MaskSet(listOf(Part(By.DISTANCE, plate = Plate.of(near, w, h), p = floatArrayOf(0f, .25f, .05f)))); val o = FloatArray(w * h); p.fill(o, w, h, floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f), w.toFloat(), h.toFloat(), null); assertTrue(o[0] > .95f && o[100 * w + 150] < .05f)
    }

    @Test fun matchingAPhoto() {
        val names = listOf("china.jpg", "flower.jpg", "coffee.png", "chelsea.png"); val dir = listOf("app/src/androidTest/assets", "src/androidTest/assets", "/home/claude/candor/app/src/androidTest/assets").map { java.io.File(it) }.first { it.isDirectory }
        val io = Class.forName("javax.imageio.ImageIO").getMethod("read", java.io.File::class.java)
        val p = names.map { n -> val i = io.invoke(null, java.io.File(dir, n)); val c = i.javaClass; val w = c.getMethod("getWidth").invoke(i) as Int; val h = c.getMethod("getHeight").invoke(i) as Int; c.getMethod("getRGB", Int::class.java, Int::class.java, Int::class.java, Int::class.java, IntArray::class.java, Int::class.java, Int::class.java).invoke(i, 0, 0, w, h, null, 0, w) as IntArray }.map { a -> IntArray(a.size / 23) { a[it * 23] or (255 shl 24) } }
        var sum = 0f; var n = 0
        for (i in p.indices) for (j in p.indices) if (i != j) { val t = System.nanoTime(); val g = Match.of(p[i], p[j]); val ms = (System.nanoTime() - t) / 1_000_000; val e = Lut.Eval(g); val s = FloatArray(3)
            val r = IntArray(p[i].size) { val c = p[i][it]; val o = floatArrayOf(((c shr 16) and 255) / 255f, ((c shr 8) and 255) / 255f, (c and 255) / 255f); e.run(o, s); (255 shl 24) or ((o[0] * 255).toInt() shl 16) or ((o[1] * 255).toInt() shl 8) or (o[2] * 255).toInt() }
            val a = Match.apart(p[i], p[j]); val b = Match.apart(r, p[j]); println("match ${names[i]} to ${names[j]}: apart $a, then $b, $ms ms, curve ${g.curves[0].map { "%.2f".format(it.y) }}, temp ${g[P.TEMP]}, sat ${g[P.SATURATION]}"); sum += b / a; n++; assertTrue(b < a * .7f) }
        println("matching leaves ${"%.0f".format(100 * sum / n)}% of the difference")
        // Matching a photo to itself changes next to nothing.
        val g = Match.of(p[0], p[0]); val o = floatArrayOf(.5f, .5f, .5f); Lut.Eval(g).run(o, FloatArray(3)); for (c in o) assertEquals(.5f, c, .02f)
    }

    @Test fun healingKeepsTheLight() {
        // Fine texture on a strong slope of light, a dark mark in the middle, copied from the darker side.
        val w = 200; val h = 120
        fun tex(x: Int, y: Int) = (((x * 7 + y * 13) % 5) - 2) * 0.012f
        fun truth(x: Int, y: Int) = 0.2f + x / 200f * 0.6f + tex(x, y)
        fun plane() = FloatArray(w * h) { val x = it % w; val y = it / w; if (hypot(x - 120f, y - 60f) < 12) 0.05f else truth(x, y) }
        val c = FloatArray(w * h) { val d = hypot(it % w - 120f, it / w - 60f); (1f - (d - 14f) / 3f).coerceIn(0f, 1f) }
        fun err(heal: Boolean): Float { val a = plane(); val b = plane(); val e = plane(); val s = plane(); Heal.cover(a, b, e, w, h, c, heal) { x, y, o -> val q = x - 60; if (q < 0) false else { for (k in 0..2) o[k] = s[y * w + q]; true } }
            var m = 0f; for (y in 45..75) for (x in 105..135) m = max(m, abs(a[y * w + x] - truth(x, y))); for (i in a.indices) if (c[i] == 0f) assertEquals(s[i], a[i], 0f); return m }
        val heal = err(true); val clone = err(false); println("a healed mark is off by $heal at most, a cloned one by $clone"); assertTrue(heal < 0.05f); assertTrue(clone > 0.15f)
        val px = IntArray(w * h) { val x = it % w; val v = if (hypot(x - 60f, it / w - 60f) < 8) 20 else if (x < 100) 120 else 220; (255 shl 24) or (v * 0x010101) }
        val at = Heal.find(px, w, h, BooleanArray(w * h) { hypot(it % w - 60f, it / w - 60f) < 10 })!!; println("source found at ${at.toList()}"); assertTrue("it came from the other surface", 60 + at[0] < 92)
    }
}
