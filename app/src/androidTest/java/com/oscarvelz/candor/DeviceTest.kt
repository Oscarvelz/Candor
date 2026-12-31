package com.oscarvelz.candor

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.oscarvelz.candor.engine.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Runs the real app on a real Android: every screen is opened and used
 * with injected touches, pictures of it are kept, and the numbers printed
 * here are the ones in the report.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class DeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val app: Context = ins.targetContext
    private val outDir = File(app.getExternalFilesDir(null), "shots").apply { mkdirs() }
    private val log = File(outDir, "numbers.txt")

    private fun say(s: String) { println(s); android.util.Log.i("CANDOR", s); log.appendText(s + "\n") }
    private fun asset(n: String): Bitmap = ins.context.assets.open(n).use { BitmapFactory.decodeStream(it) }.let { Imaging.copy(it) }
    private fun assetUri(n: String): String { val f = File(app.cacheDir, n); ins.context.assets.open(n).use { i -> f.outputStream().use { i.copyTo(it) } }; return Uri.fromFile(f).toString() }
    private fun keep(b: Bitmap, n: String) { FileOutputStream(File(outDir, "$n.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    private fun shot(n: String) { ins.waitForIdleSync(); SystemClock.sleep(350); ins.uiAutomation.takeScreenshot()?.let { b -> FileOutputStream(File(outDir, "$n.jpg")).use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) } } }
    private fun px(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
    private fun off(a: Int, b: Int) = max(max(abs((a ushr 24) - (b ushr 24)), abs(((a ushr 16) and 255) - ((b ushr 16) and 255))), max(abs(((a ushr 8) and 255) - ((b ushr 8) and 255)), abs((a and 255) - (b and 255))))
    private fun ui(f: () -> Unit) = ins.runOnMainSync(f)

    /** A detailed made-up photo of any size, from the test pictures. */
    private fun big(w: Int, h: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { o ->
        val c = Canvas(o); val p = Paint(Paint.FILTER_BITMAP_FLAG)
        c.drawBitmap(asset("china.jpg"), null, android.graphics.Rect(0, 0, w, h), p)
        val r = java.util.Random(4); val row = IntArray(w)
        for (y in 0 until h) { o.getPixels(row, 0, w, 0, y, w, 1); for (x in 0 until w) { val n = r.nextInt(9) - 4; val v = row[x]
            row[x] = Color.rgb((Color.red(v) + n).coerceIn(0, 255), (Color.green(v) + n).coerceIn(0, 255), (Color.blue(v) + n).coerceIn(0, 255)) }; o.setPixels(row, 0, w, 0, y, w, 1) } }

    private fun photo(b: Bitmap, cx: Float, cy: Float, s: Float, rot: Float = 0f) = PLayer(System.nanoTime(), "p", b, b, null, cx, cy, s, rot)
    private fun adjust(b: Bitmap, g: Grade) = PLayer(System.nanoTime(), "a", Drafts.BLANK, Drafts.BLANK, null, b.width / 2f, b.height / 2f, 1f, 0f, kind = Kind.ADJUST, grade = g, lw = b.width, lh = b.height)

    private fun stack(base: Bitmap): List<PLayer> {
        val cat = asset("chelsea.png")
        return listOf(
            photo(cat, base.width * 0.3f, base.height * 0.62f, base.width / 1500f, 12f).apply { shadow = 60; outline = 30; mode = Mode.NORMAL },
            adjust(base, Looks.byId("mono")?.grade ?: Looks.byId("silver")!!.grade).apply { clip = true; opacity = 180 },
            PLayer(System.nanoTime(), "g", Drafts.BLANK, Drafts.BLANK, null, base.width / 2f, base.height / 2f, 1f, 0f, kind = Kind.FILL, mode = Mode.SOFT_LIGHT, opacity = 150, fill = Paintwork(Color.rgb(242, 179, 107), Color.rgb(35, 58, 102), Paintwork.LINEAR), lw = base.width, lh = base.height),
            adjust(base, Looks.byId("harbor")!!.grade),
            photo(asset("flower.jpg"), base.width * 0.75f, base.height * 0.3f, base.width / 1800f, -8f).apply { mode = Mode.SCREEN; opacity = 200; feather = 12 })
    }

    // ---------- the compositor ----------

    @Test fun a1_exportEqualsScreen() {
        val b = asset("china.jpg"); val s = Scene(b, stack(b))
        val full = Compositor.full(s); val view = Compositor.view(s, 1f, 0f, 0f, b.width, b.height)
        val x = px(full); val y = px(view); var many = 0; var worst = 0
        for (i in x.indices) { val d = off(x[i], y[i]); if (d > 1) many++; worst = max(worst, d) }
        say("export vs screen, 5 layers: $many of ${x.size} pixels differ by more than 1, worst $worst")
        keep(full, "stack")
        assertTrue(many < x.size / 1000)
    }

    @Test fun a2_oneStripEqualsMany() {
        // 1500 rows cross three strips of 512; a seam would show as a line.
        val b = big(1100, 1500); val s = Scene(b, listOf(adjust(b, Grade.of(P.CLARITY to 50, P.TEXTURE to 40, P.SHARPEN to 60, P.SHADOWS to 40, P.GRAIN to 30, P.VIGNETTE to -40))))
        val x = px(Compositor.full(s)); val y = px(Compositor.view(s, 1f, 0f, 0f, b.width, b.height)); var many = 0; var worst = 0
        for (i in x.indices) { val d = off(x[i], y[i]); if (d > 0) many++; worst = max(worst, d) }
        say("strips vs one piece at 1100x1500: $many of ${x.size} pixels differ, worst $worst"); assertTrue(worst <= 4 && many < x.size / 500)
    }

    @Test fun a3_emptyStackIsUntouched() {
        val b = asset("coffee.png"); assertArrayEquals(px(b), px(Compositor.full(Scene(b))))
        assertArrayEquals(px(b), px(Compositor.full(Scene(b, listOf(adjust(b, Grade()))))))
    }

    @Test fun a4_maskLimitsAnAdjustment() {
        val b = asset("china.jpg"); val l = adjust(b, Grade.of(P.EXPOSURE to -80))
        val m = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK); Canvas(this).drawRect(0f, 0f, 320f, b.height.toFloat(), Paint().apply { color = Color.WHITE }) }
        l.alphaMask = m; val o = Compositor.full(Scene(b, listOf(l)))
        assertEquals(b.getPixel(500, 200), o.getPixel(500, 200)); assertTrue(Color.green(o.getPixel(100, 100)) < Color.green(b.getPixel(100, 100)) - 40)
    }

    @Test fun a5_clipStaysInsideItsLayer() {
        val b = asset("china.jpg"); val p = photo(asset("coffee.png"), 320f, 210f, 0.4f)
        val fill = PLayer(2, "f", Drafts.BLANK, Drafts.BLANK, null, 320f, 210f, 1f, 0f, kind = Kind.FILL, fill = Paintwork(Color.RED), clip = true, lw = b.width, lh = b.height)
        val o = Compositor.full(Scene(b, listOf(p, fill)))
        assertEquals(Color.RED, o.getPixel(320, 210)); assertEquals(b.getPixel(20, 20), o.getPixel(20, 20))
    }

    private fun masked(b: Bitmap, g: Grade, vararg q: Part, invert: Boolean = false) = adjust(b, g).apply { mask = MaskSet(q.toList(), invert) }

    @Test fun a6_masksKeepTheRestExactly() {
        val b = asset("china.jpg"); val x = px(b); val bright = Grade.of(P.EXPOSURE to 40, P.TEMP to 30)
        fun changed(l: PLayer, n: String): BooleanArray { val s = Scene(b, listOf(l)); val y = px(Compositor.full(s)); val z = px(Compositor.view(s, 1f, 0f, 0f, b.width, b.height)); var w = 0; for (i in y.indices) w = max(w, off(y[i], z[i])); assertTrue("$n: screen and file differ by $w", w <= 1); return BooleanArray(x.size) { x[it] != y[it] } }
        val round = changed(masked(b, bright, Part(By.RADIAL, p = floatArrayOf(0.5f, 0.3f, 0.1f, 0.08f, 0.4f, 0.5f))), "radial"); var out = 0; for (i in round.indices) if (round[i] && hypot((i % 640 - 320).toDouble(), (i / 640 - 192).toDouble()) > 66) out++
        val o = FloatArray(3); val c = b.getPixel(600, 40); Guide.lab(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f, o); val sky = changed(masked(b, bright, Part(By.COLOR, p = floatArrayOf(0.1f) + o)), "color"); assertTrue(sky[40 * 640 + 600]); assertFalse(sky[170 * 640 + 200])
        val dark = changed(masked(b, bright, Part(By.LIGHT, p = floatArrayOf(0f, 0.2f, 0.05f))), "light"); var wrong = 0; for (i in dark.indices) if (dark[i] && Planes.luma(x[i]) > 0.26f) wrong++
        // An edit below the mask must not move a mask that reads light.
        val lifted = Scene(b, listOf(adjust(b, Grade.of(P.EXPOSURE to 60)), masked(b, Grade.of(P.SATURATION to -100), Part(By.LIGHT, p = floatArrayOf(0f, 0.2f, 0.05f))))); val m = Compositor.maskPicture(b, lifted.layers[1]); val first = px(m).count { it and 255 > 127 }
        say("masks: $out pixels changed outside a radial one, $wrong bright pixels touched by a mask for darks, $first pixels in it whatever is edited below"); assertEquals(0, out); assertEquals(0, wrong); assertTrue(first > 2000)
        val both = Compositor.full(Scene(b, listOf(masked(b, Grade.of(P.EXPOSURE to -70), Part(By.LINEAR, p = floatArrayOf(0.5f, 0.1f, 0.5f, 0.4f)), Part(By.RADIAL, Join.SUBTRACT, p = floatArrayOf(0.33f, 0.2f, 0.2f, 0.2f, 0f, 0.3f)))))); keep(both, "mask-linear-minus-radial")
        // Large photo: the soft edge of an exact shape costs nothing, and how long it takes.
        val w = big(4000, 3000); val l = masked(w, bright, Part(By.RADIAL, p = floatArrayOf(0.5f, 0.375f, 0.3f, 0.2f, 0f, 0.5f)), Part(By.COLOR, Join.INTERSECT, p = floatArrayOf(0.2f) + o)); val t = SystemClock.elapsedRealtime(); Compositor.full(Scene(w, listOf(l))); say("a mask of two pieces on 12 MP, full size: ${SystemClock.elapsedRealtime() - t} ms")
    }

    @Test fun a7_maskSurvivesTheDraft() {
        val b = asset("china.jpg"); val id = "1700000000006"; val dir = File(Drafts.root(app), id).apply { deleteRecursively(); mkdirs() }; val sh = Shelf(dir, app)
        val k = Stroker(Plate(640, 427), 0.5f, false); k.to(100f, 100f, 40f, 1f); k.to(300f, 220f, 20f, 0.6f)
        val l = masked(b, Grade.of(P.EXPOSURE to 50), Part(By.BRUSH, p = floatArrayOf(12f), plate = k.plate()), Part(By.LINEAR, Join.SUBTRACT, true, floatArrayOf(0.2f, 0.1f, 0.4f, 0.3f)), invert = true); val s = EditorState(Ground(b), listOf(l), emptyList(), 0)
        Drafts.save(sh, s, History(File(app.cacheDir, "h9").apply { mkdirs() }, 1L shl 30), emptyList())
        val o = Drafts.open(app, Drafts.Draft(id, dir, 0), Shelf(dir, app), History(File(app.cacheDir, "h10").apply { mkdirs() }, 1L shl 30))!!
        assertArrayEquals(px(Compositor.full(Scene(b, listOf(l)))), px(Compositor.full(Scene(o.state.base, o.state.layers)))); Drafts.delete(Drafts.Draft(id, dir, 0))
    }

    // ---------- drafts and history ----------

    @Test fun b1_draftFrom140Opens() {
        // The files exactly as 1.4.0 wrote them.
        val dir = File(Drafts.root(app), "1700000000000").apply { deleteRecursively(); mkdirs() }
        val b = asset("china.jpg"); val c = asset("chelsea.png")
        fun w(n: String, x: Bitmap) = FileOutputStream(File(dir, n)).use { x.compress(Bitmap.CompressFormat.PNG, 100, it) }
        w("work.png", b); w("orig.png", b); w("pl-77.png", c); w("pl-77-src.png", c)
        w("pl-77-mask.png", Bitmap.createBitmap(c.width, c.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE); Canvas(this).drawRect(0f, 0f, 80f, 300f, Paint().apply { color = Color.BLACK }) })
        File(dir, "layers.json").writeText("""[{"text":"Hola","nx":0.5,"ny":0.9,"size":0.09,"color":-1}]""")
        File(dir, "players.json").writeText(JSONArray().put(JSONObject("""{"id":77,"name":"Layer 1","cx":200,"cy":200,"scale":0.6,"rotation":15,"opacity":230,"visible":true,"flipH":true,"feather":4,"shadow":40,"bright":12,"contrast":10,"sat":-20}""")).toString())
        File(dir, "ts.txt").writeText("1700000000000")
        val d = Drafts.list(app).first { it.id == "1700000000000" }
        val l = Drafts.loadPlayers(d, app); val t = Drafts.loadLayers(d)
        assertEquals(1, l.size); assertEquals(1, t.size); assertEquals("Hola", t[0].text)
        l[0].let { assertEquals(Kind.PHOTO, it.kind); assertEquals(Mode.NORMAL, it.mode); assertEquals(230, it.opacity); assertTrue(it.flipH); assertEquals(12, it.bright); assertNotNull(it.alphaMask) }
        keep(Compositor.full(Scene(Drafts.loadWork(d)!!, l, t)), "draft-140")
        Drafts.delete(d)
    }

    @Test fun b2_draftRoundTrip() {
        val b = asset("china.jpg"); val s = stack(b); s[3].grade!!.curves[0] = listOf(Grade.Pt(0f, .1f), Grade.Pt(.5f, .6f), Grade.Pt(1f, 1f))
        val t = listOf(TLayer("Uno\ndos", .4f, .3f, .08f, Color.YELLOW, 3, 12f, 200, 20, false, 0xCC112233.toInt()))
        val id = Drafts.save(app, null, b, b, t, s); val d = Drafts.list(app).first { it.id == id }
        val s2 = Drafts.loadPlayers(d, app); assertEquals(s.size, s2.size); assertEquals(t, Drafts.loadLayers(d)); assertEquals(s[3].grade, s2[3].grade); assertEquals(s[2].fill, s2[2].fill)
        val x = px(Compositor.full(Scene(b, s, t))); val y = px(Compositor.full(Scene(Drafts.loadWork(d)!!, s2, t))); var worst = 0; for (i in x.indices) worst = max(worst, off(x[i], y[i]))
        say("draft saved and opened again: worst pixel difference $worst"); assertTrue(worst <= 1)
        val t0 = SystemClock.elapsedRealtime(); Drafts.save(app, id, b, b, t, s); val again = SystemClock.elapsedRealtime() - t0; say("saving an unchanged draft again: $again ms")
        Drafts.delete(d)
    }

    @Test fun b3_undoBringsBackEveryPixel() {
        val dir = File(app.cacheDir, "h-test").apply { deleteRecursively(); mkdirs() }
        // Twelve pictures of about 1 MB: a budget of 5 MB forces the older steps to disk.
        val h = History(dir, 5_000_000L); val steps = (0 until 12).map { i -> asset("china.jpg").also { Canvas(it).drawColor(Color.argb(60, i * 20, 40, 200 - i * 10)) } }
        fun st(i: Int) = EditorState(Ground(steps[i]), emptyList(), emptyList(), -1)
        val copies = steps.map { px(it) }
        for (i in 0 until 11) { h.push(st(i), "Step $i"); h.trim(st(i + 1)) }
        val asleep = dir.listFiles()!!.size
        var now = st(11); for (i in 10 downTo 0) { now = h.undo(now)!!; assertArrayEquals("step $i", copies[i], px(now.base)) }
        assertFalse(h.canUndo); for (i in 1..11) { now = h.redo(now)!!; assertArrayEquals("redo $i", copies[i], px(now.base)) }
        // Any line of the history, in any order.
        for (i in listOf(3, 9, 0, 11, 5)) { now = h.go(i, now)!!; assertEquals(i, h.depth); assertArrayEquals("jump to $i", copies[i], px(now.base)) }
        assertEquals("Step 4", h.list[5].label); assertEquals(12, h.list.size)
        say("undo, redo and jumps over 11 steps: every pixel equal, $asleep steps had gone to disk"); assertTrue(asleep > 0); dir.deleteRecursively()
    }

    @Test fun b4_maskPaintingDoesNotTouchTheStepBefore() {
        val l = photo(asset("chelsea.png"), 200f, 200f, 1f); l.ownMask(); val h = History(File(app.cacheDir, "h2").apply { mkdirs() }, 1L shl 30)
        val b = Ground(asset("china.jpg")); h.push(EditorState(b, listOf(l), emptyList(), 0)); val before = px(l.alphaMask!!)
        Canvas(l.ownMask()).drawColor(Color.BLACK); val s = h.undo(EditorState(b, listOf(l), emptyList(), 0))!!
        assertArrayEquals(before, px(s.layers[0].alphaMask!!))
    }

    private fun jpeg(name: String, b: Bitmap, q: Int = 95) = File(app.cacheDir, name).apply { FileOutputStream(this).use { b.compress(Bitmap.CompressFormat.JPEG, q, it) } }
    private fun mean(a: Bitmap, b: Bitmap): Double { val x = px(a); val y = px(b); var s = 0L; for (i in x.indices) s += abs(Color.red(x[i]) - Color.red(y[i])) + abs(Color.green(x[i]) - Color.green(y[i])) + abs(Color.blue(x[i]) - Color.blue(y[i])); return s / (3.0 * x.size) }

    /** Does the photo get worse when it is edited again and again? */
    @Test fun b5_manyRoundsEqualOne() {
        val file = jpeg("rounds.jpg", big(2400, 1600)); val id = "1700000000001"; val dir = File(Drafts.root(app), id).apply { deleteRecursively(); mkdirs() }; file.copyTo(File(dir, "source"))
        fun frame(s: EditorState, c: Crop): EditorState { val m = android.graphics.Matrix(); s.ground.crop.matrix().invert(m); m.postConcat(c.matrix()); val l = s.layers.map { it.snap() }; val t = s.texts.toMutableList()
            Frames.carry(m, s.ground.crop.w, s.ground.crop.h, c.w, c.h, l, t); return EditorState(Ground(s.ground.raw, c, s.ground.link), l, t, -1) }
        val last = Grade.of(P.EXPOSURE to 14, P.CONTRAST to 18, P.SHADOWS to 30, P.SHARPEN to 25); val end = Crop(2400, 1600, 1, false, 3.4f, 120, 260, 1300, 1800)
        // Ten evenings with the same photo: open the draft, move sliders, crop another way, save, close the app.
        val rnd = java.util.Random(8)
        for (round in 0 until 10) {
            val sh = Shelf(dir, app); val h = History(File(app.cacheDir, "h-$round").apply { deleteRecursively(); mkdirs() }, 200_000_000L)
            var s = if (round == 0) { val b = Photos.decode(app, Uri.fromFile(File(dir, "source")))!!; sh.knowSource(b); EditorState(Ground(b), listOf(adjust(b, Grade())), emptyList(), -1) }
                else Drafts.open(app, Drafts.Draft(id, dir, 0), sh, h)!!.state
            repeat(8) { k -> h.push(s, "Round $round, $k"); val g = if (round == 9 && k == 7) last.copy() else Grade.of(P.EXPOSURE to rnd.nextInt(100) - 50, P.CONTRAST to rnd.nextInt(100) - 50, P.SATURATION to rnd.nextInt(100) - 50)
                s = EditorState(s.ground, s.layers.map { it.snap().apply { grade = g } }, s.texts, -1) }
            h.push(s, "Crop"); s = frame(s, if (round == 9) end else Crop(2400, 1600, rnd.nextInt(4), rnd.nextBoolean(), rnd.nextFloat() * 20 - 10, 200, 200, 900, 900))
            Drafts.save(sh, s, h, emptyList())
        }
        val sh = Shelf(dir, app); val h = History(File(app.cacheDir, "h-x").apply { mkdirs() }, 200_000_000L); val s = Drafts.open(app, Drafts.Draft(id, dir, 0), sh, h)!!.state
        val many = Compositor.full(Scene(s.base, s.layers, s.texts))
        val clean = Photos.decode(app, Uri.fromFile(file))!!; val one = Frames.render(clean, end)
        val once = Compositor.full(Scene(one, listOf(adjust(one, last))))
        var diff = 0; val x = px(many); val y = px(once); for (i in x.indices) if (x[i] != y[i]) diff++
        say("10 rounds of opening, 80 slider moves, 10 crops and saving the draft: $diff of ${x.size} pixels differ from editing once; ${h.list.size} steps kept; draft folder ${dir.listFiles()!!.sumOf { it.length() } / 1000} KB for a ${file.length() / 1000} KB photo")
        assertEquals(0, diff)
        // The same ten rounds through a saved JPEG, for scale.
        var j = clean; val losses = ArrayList<String>(); for (i in 1..10) { j = Photos.decode(app, Uri.fromFile(jpeg("again.jpg", Frames.render(j, Crop(j.width, j.height, 0, false, 0f, 1, 1, j.width - 2, j.height - 2)))))!!
            if (i == 1 || i == 5 || i == 10) losses.add("$i: %.2f".format(mean(j, Frames.render(clean, Crop(2400, 1600, 0, false, 0f, i, i, 2400 - 2 * i, 1600 - 2 * i))))) }
        say("the same photo saved as JPEG 95 and opened again, average error in levels after rounds ${losses.joinToString(", ")}")
        Drafts.delete(Drafts.Draft(id, dir, 0))
    }

    @Test fun b6_historyAndVersionsSurviveClosing() {
        val id = "1700000000002"; val dir = File(Drafts.root(app), id).apply { deleteRecursively(); mkdirs() }; val sh = Shelf(dir, app); val h = History(File(app.cacheDir, "h6").apply { mkdirs() }, 1L shl 30)
        val b = asset("china.jpg"); val c = Imaging.copy(b).also { Canvas(it).drawRect(10f, 10f, 200f, 200f, Paint().apply { color = Color.GREEN }) }; val t = listOf(TLayer("Hola", .5f, .5f, .1f, Color.WHITE))
        val s0 = EditorState(Ground(b), emptyList(), emptyList(), -1); val s1 = EditorState(Ground(b), stack(b), emptyList(), -1); val s2 = EditorState(Ground(c), s1.layers, t, -1)
        val want = listOf(s0, s1, s2).map { px(Compositor.full(Scene(it.base, it.layers, it.texts))) }
        h.push(s0, "Layers"); h.push(s1, "Remove"); val v = Drafts.Version("Before the text", 5L, sh.json(s1)); Drafts.save(sh, s2, h, listOf(v))
        val back = h.undo(s2)!!; Drafts.save(sh, back, h, listOf(v))   // closed while one step back
        val sh2 = Shelf(dir, app); val h2 = History(File(app.cacheDir, "h7").apply { mkdirs() }, 1L shl 30); val o = Drafts.open(app, Drafts.Draft(id, dir, 0), sh2, h2)!!
        assertEquals(listOf("Opened", "Layers", "Remove"), h2.list.map { it.label }); assertEquals(1, h2.depth); assertTrue(h2.canRedo)
        fun same(n: Int, s: EditorState) { val y = px(Compositor.full(Scene(s.base, s.layers, s.texts))); var w = 0; for (i in y.indices) w = max(w, off(want[n][i], y[i])); assertTrue("step $n differs by $w", w <= 1) }
        same(1, o.state); var n = h2.redo(o.state)!!; same(2, n); n = h2.go(0, n)!!; same(0, n); assertEquals("Before the text", o.versions[0].name); same(1, sh2.state(o.versions[0].state))
        say("history and versions after closing the app: 3 of 3 steps and the version look the same"); Drafts.delete(Drafts.Draft(id, dir, 0))
    }

    @Test fun b7_cropsComeBackAndToolsLandInTheFullPhoto() {
        val b = big(900, 600); val p0 = px(b)
        // Quarter turns, mirrors and cuts give back every pixel.
        for (k in 0..3) for (f in listOf(false, true)) { val c = Crop(900, 600, k, f, 0f, 30, 40, 300, 200); val s = Frames.render(b, c); val m = c.matrix(); val inv = android.graphics.Matrix(); m.invert(inv)
            for (q in listOf(0 to 0, 299 to 199, 120 to 7)) { val a = floatArrayOf(q.first + .5f, q.second + .5f); inv.mapPoints(a); assertEquals(b.getPixel(a[0].toInt(), a[1].toInt()), s.getPixel(q.first, q.second)) }
            // A tool changes some pixels inside the frame: the full photo gets exactly those.
            val after = Imaging.copy(s); for (x in 50 until 90) for (y in 60 until 80) after.setPixel(x, y, Color.MAGENTA)
            val g = Frames.putBack(Ground(b, c), s, after); assertEquals(c, g.crop); assertArrayEquals(px(after), px(Frames.render(g.raw, c))); val p1 = px(g.raw); assertEquals(800, p1.indices.count { p1[it] != p0[it] }) }
        // At an angle only the changed part is written back.
        val c = Crop(900, 600, 0, false, 5f, 100, 80, 600, 400); val s = Frames.render(b, c); val after = Imaging.copy(s); Canvas(after).drawCircle(300f, 200f, 40f, Paint().apply { color = Color.CYAN })
        val g = Frames.putBack(Ground(b, c), s, after); val p1 = px(g.raw); val n = p1.indices.count { p1[it] != p0[it] }; val r = Frames.render(g.raw, c)
        assertTrue("changed $n", n in 4000..7000); assertEquals(Color.CYAN, r.getPixel(300, 200)); assertEquals(s.getPixel(20, 20), r.getPixel(20, 20))
        say("tools inside a crop: exact for the 8 straight ways, at an angle only $n of ${p0.size} pixels of the full photo are touched")
    }

    // ---------- speed ----------

    private inline fun time(n: Int = 3, f: () -> Unit): Long { var best = Long.MAX_VALUE; repeat(n) { val t = System.nanoTime(); f(); best = minOf(best, System.nanoTime() - t) }; return best / 1_000_000 }

    @Test fun c1_speed() {
        say("machine: ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${Build.SUPPORTED_ABIS[0]}, ${Par.cores} cores, ${if (app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) "debuggable" else "optimized"} build")
        val b = big(4000, 3000)
        val m = Old140.adjustMatrix(12, 15, 10, 8, 5)
        val oldAdj = time { Old140.sharpen(Old140.applyMatrix(b, m), 0.8f) }
        val g = Grade.of(P.EXPOSURE to 12, P.CONTRAST to 15, P.SATURATION to 10, P.TEMP to 8, P.FADE to 5, P.SHARPEN to 40)
        val newAdj = time { Develops.whole(b, g) }
        say("12 MP, light + colour + sharpen, full size: 1.4.0 $oldAdj ms, now $newAdj ms")
        val one = Grade.of(P.EXPOSURE to 12, P.CONTRAST to 15, P.SATURATION to 10, P.TEMP to 8); say("12 MP, colour only: 1.4.0 matrix ${time { Old140.applyMatrix(b, m) }} ms, now 3D table ${time { Develops.whole(b, one) }} ms")
        val look = Looks.byId("harbor")!!.grade; say("12 MP, a full film look (table, local light, halation, grain): ${time { Develops.whole(b, look) }} ms")
        Par.limit = 1; say("   the same on one core: ${time(1) { Develops.whole(b, look) }} ms"); Par.limit = 0
        // A slider on screen: phone-sized frame.
        val k = 1080f / b.width; val s = Scene(b, listOf(adjust(b, look))); Compositor.view(s, k, 0f, 0f, 1080, 810)
        var i = 0; say("one screen frame 1080x810 while a slider moves, film look: ${time(6) { s.layers[0].grade!![P.EXPOSURE] = (i++).toFloat(); Compositor.view(s, k, 0f, 0f, 1080, 810) }} ms")
        val five = Scene(b, stack(b)); Compositor.view(five, k, 0f, 0f, 1080, 810)
        say("one screen frame, five layers, dragging a photo: ${time(6) { five.layers[4].cx += 5f; Compositor.view(five, k, 0f, 0f, 1080, 810) }} ms")
        say("full-size export of the five layers, 12 MP: ${time(2) { Compositor.full(five) }} ms")
        // While a finger drags, a slow phone draws fewer pixels and the full frame follows when it stops.
        for (q in floatArrayOf(0.55f, 0.36f)) say("   the live frame while dragging at ${(q * 100).toInt()}% size: film look ${time(6) { s.layers[0].grade!![P.EXPOSURE] = (i++).toFloat(); Compositor.view(s, k * q, 0f, 0f, (1080 * q).toInt(), (810 * q).toInt()) }} ms, five layers ${time(6) { five.layers[4].cx += 5f; Compositor.view(five, k * q, 0f, 0f, (1080 * q).toInt(), (810 * q).toInt()) }} ms")
        // One undo step.
        val old = time { val c = Imaging.copy(b); FileOutputStream(File(app.cacheDir, "u.png")).use { c.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        val h = History(File(app.cacheDir, "h3").apply { mkdirs() }, 1L shl 30); val t = System.nanoTime(); h.push(EditorState(Ground(b), five.layers, emptyList(), 0)); val us = (System.nanoTime() - t) / 1000
        say("one undo step on 12 MP: 1.4.0 $old ms (copy + PNG, one photo, no layers), now ${us / 1000f} ms")
        // Filling a mark.
        val mask = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888); Canvas(mask).drawCircle(2900f, 1500f, 90f, Paint().apply { color = Color.WHITE })
        say("remove a 180 px mark from 12 MP, no model: 1.4.0 ${time(1) { Old140.inpaint(b, mask) }} ms, now ${time(2) { Imaging.inpaint(b, mask) }} ms")
        // Android compiles code while it runs, so the first rows above were measured cold. The same two again, warm.
        say("warm again: light + colour + sharpen 1.4.0 ${time(4) { Old140.sharpen(Old140.applyMatrix(b, m), 0.8f) }} ms, now ${time(4) { Develops.whole(b, g) }} ms; film look ${time(4) { Develops.whole(b, look) }} ms, on one core ${run { Par.limit = 1; time(2) { Develops.whole(b, look) }.also { Par.limit = 0 } }} ms")
        val rt = Runtime.getRuntime(); say("memory after the bench: java ${(rt.totalMemory() - rt.freeMemory()) / 1_000_000} MB, native ${Debug.getNativeHeapAllocatedSize() / 1_000_000} MB")
    }

    @Test fun c2_beforeAndAfterPictures() {
        val names = listOf("china.jpg", "flower.jpg", "coffee.png")
        val old = listOf("Vivid", "Warm", "Mono"); val now = listOf("pop", "goldenhour", "redfilter")
        for (n in names) { val b = asset(n); val w = b.width; val h = b.height; val o = Bitmap.createBitmap(w * 3 + 20, h * 2 + 10, Bitmap.Config.ARGB_8888); val c = Canvas(o); c.drawColor(Color.BLACK)
            for (i in 0..2) { val f = Old140.filters.first { it.name == old[i] }; c.drawBitmap(Old140.applyMatrix(b, f.matrix), i * (w + 10f), 0f, null); c.drawBitmap(Develops.whole(b, Looks.byId(now[i])!!.grade), i * (w + 10f), h + 10f, null) }
            keep(o, "filters-old-top-new-bottom-${n.substringBefore('.')}") }
        val b = asset("china.jpg"); val m = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888); Canvas(m).apply { val p = Paint().apply { color = Color.WHITE }; drawRoundRect(395f, 226f, 505f, 262f, 12f, 12f, p); drawCircle(560f, 250f, 26f, p) }
        val o = Bitmap.createBitmap(b.width * 3 + 20, b.height, Bitmap.Config.ARGB_8888); Canvas(o).apply { drawBitmap(b, 0f, 0f, null); drawBitmap(m, 0f, 0f, Paint().apply { colorFilter = android.graphics.PorterDuffColorFilter(Color.RED, android.graphics.PorterDuff.Mode.SRC_IN) })
            drawBitmap(Old140.inpaint(b, m), b.width + 10f, 0f, null); drawBitmap(Imaging.inpaint(b, m), b.width * 2 + 20f, 0f, null) }
        keep(o, "fill-marked-old-new")
    }

    // ---------- the AI tools, with the published models ----------

    private fun models(): Boolean = Pack.allReady(app) && Pack.allReady(app, Pack.BEST)

    /** The engines come in as they do for anyone: from the app's own address, one of them cut halfway and picked up again. */
    @Test fun d0_downloadTheEngines() {
        Pack.deleteAll(app); val lama = Pack.FILES.first { it.file == Pack.LAMA }; val one = listOf(lama)
        try { Pack.download(app, one) { _, _, _, f -> if (f > 0.7f) throw IllegalStateException("cut on purpose") }; fail("the cut did not happen") } catch (e: IllegalStateException) { assertEquals("cut on purpose", e.message) }
        val kept = File(Pack.dir(app), lama.file + ".part").length(); say("download cut on purpose with ${kept / 1_000_000} of ${lama.bytes / 1_000_000} MB here"); assertTrue(kept > lama.bytes * 0.69)
        var first = -1f; assertTrue(Pack.download(app, one) { _, _, _, f -> if (first < 0) first = f }); say("went on from ${(first * 100).toInt()} percent"); assertTrue(first > 0.69f)
        for ((n, s) in listOf("everyday" to Pack.FILES, "best" to Pack.BEST)) { val a = SystemClock.elapsedRealtime(); assertTrue(Pack.download(app, s) { _, _, _, _ -> }); say("$n set, ${Pack.megabytes(s)} MB, all fingerprints right, ${(SystemClock.elapsedRealtime() - a) / 1000} s") }
        for (f in Pack.FILES + Pack.BEST) assertEquals(f.sha256, Pack.sha256(Pack.file(app, f.file)))
    }

    @Test fun d1_aiTools() {
        assertTrue("the engines did not come in", models())
        val cat = asset("chelsea.png"); val flower = asset("flower.jpg"); val china = asset("china.jpg")
        var most = 0
        fun t(n: String, f: () -> Unit) { val a = SystemClock.elapsedRealtime(); f(); val ms = SystemClock.elapsedRealtime() - a; val mi = Debug.MemoryInfo(); Debug.getMemoryInfo(mi); most = max(most, mi.totalPss + mi.totalSwappablePss); say("AI $n: $ms ms, the app holds ${mi.totalPss / 1000} MB after it") }
        t("subject cutout, quick") { keep(Imaging.applyAlphaMask(cat, Ai.cutoutGeneral(app, cat, false)), "ai-cutout-cat-quick") }
        say("   this phone can run the best cutout: ${Ai.bestCutout(app)}")
        t("subject cutout, best") { keep(Imaging.applyAlphaMask(cat, Ai.cutoutGeneral(app, cat, true)), "ai-cutout-cat-best") }
        t("subject cutout, best, flower") { keep(Imaging.applyAlphaMask(flower, Ai.cutoutGeneral(app, flower, true)), "ai-cutout-flower") }
        t("person cutout model runs") { Ai.cutoutPeople(app, cat) }
        val m = Bitmap.createBitmap(640, 427, Bitmap.Config.ARGB_8888); Canvas(m).drawRoundRect(395f, 226f, 505f, 262f, 12f, 12f, Paint().apply { color = Color.WHITE })
        t("remove") { val r = Ai.inpaintAi(app, china, m); keep(r, "ai-remove-china"); var same = 0; var out = 0
            for (y in 0 until 427) for (x in 0 until 640) if (x < 380 || x > 520 || y < 211 || y > 277) { out++; if (china.getPixel(x, y) == r.getPixel(x, y)) same++ }
            say("   pixels away from the paint left exactly as they were: $same of $out"); assertEquals(out, same) }
        t("select, first tap") { keep(Imaging.applyAlphaMask(china, Ai.selectTaps(app, china, listOf(PointF(200f, 170f) to true))), "ai-select-1") }
        t("find the sky") { val m = Ai.sky(app, china); keep(Imaging.applyAlphaMask(china, m), "ai-sky-china"); val k = m.width / 640f; fun v(x: Int, y: Int) = m.getPixel((x * k).toInt(), (y * k).toInt()) and 255
            say("   sky at the top corners ${v(20, 20)} and ${v(620, 20)}, on the roof ${v(200, 170)}, on the bush ${v(560, 400)}, on the lake ${v(450, 235)}"); assertTrue(v(450, 235) < 60); assertTrue(v(20, 20) > 230 && v(620, 20) > 230 && v(200, 170) < 20 && v(560, 400) < 20) }
        t("no sky behind a flower") { val m = Ai.sky(app, flower); var on = 0; for (x in 0 until m.width step 3) for (y in 0 until m.height step 3) if (m.getPixel(x, y) and 255 > 127) on++; say("   sky found in the flower photo: $on points"); assertTrue(on * 180 <= m.width * m.height) }
        t("select, second tap takes a part away") { keep(Imaging.applyAlphaMask(china, Ai.selectTaps(app, china, listOf(PointF(200f, 170f) to true, PointF(230f, 380f) to false))), "ai-select-2") }
        t("depth and lens blur") { val d = Ai.depth(app, flower); keep(Ai.lensBlur(flower, d, d.autoFocus, 0.7f, 0.6f), "ai-blur-flower")
            say("   focus found at ${"%.2f".format(d.autoFocus)}, faces ${d.faces.size}, flower ${"%.2f".format(d.at(310f, 240f))}, leaves behind ${"%.2f".format(d.at(560f, 60f))}"); assertEquals("faces on a flower", 0, d.faces.size)
            keep(Bitmap.createBitmap(IntArray(d.w * d.h) { val v = (d.near[it] * 255).toInt(); Color.rgb(v, v, v) }, d.w, d.h, Bitmap.Config.ARGB_8888), "ai-depth-flower") }
        t("depth and lens blur, cat") { val d = Ai.depth(app, cat); keep(Ai.lensBlur(cat, d, d.at(180f, 150f), 0.8f, 0.6f), "ai-blur-cat") }
        // Noise made by hand, so the clean photo is known and the gain can be measured. The quick model was
        // trained on real phone noise and gains less on this kind; on real ISO 6400 and 25600 shots both were measured apart.
        val rnd = java.util.Random(5); val part = Bitmap.createBitmap(china, 40, 30, 480, 360)
        val noisy = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888).also { o -> for (y in 0 until 360) for (x in 0 until 480) { val c = part.getPixel(x, y); val n = { v: Int -> (v + rnd.nextGaussian() * 22).toInt().coerceIn(0, 255) }; o.setPixel(x, y, Color.rgb(n(Color.red(c)), n(Color.green(c)), n(Color.blue(c)))) } }
        fun off(a: Bitmap): Double { var s = 0.0; for (y in 0 until 360) for (x in 0 until 480) { val p = a.getPixel(x, y); val q = part.getPixel(x, y); s += (Color.green(p) - Color.green(q)).let { it * it }.toDouble() }; return 10 * Math.log10(255.0 * 255 / (s / (480 * 360))) }
        keep(noisy, "ai-noise-before"); say("   noise: ${"%.1f".format(off(noisy))} dB before")
        for (b in listOf(false, true)) t("clean noise, ${if (b) "best" else "quick"}") { val r = Ai.clean(app, noisy, b)!!; keep(r, "ai-noise-${if (b) "best" else "quick"}"); say("   ${"%.1f".format(off(r))} dB after"); assertTrue(off(r) > off(noisy) + (if (b) 4 else 1)) }
        // A small thing far away gets a second, closer look; both answers must agree on where it is.
        val wide = Bitmap.createBitmap(2400, 1600, Bitmap.Config.ARGB_8888).also { o -> Canvas(o).apply { drawBitmap(china, null, android.graphics.RectF(0f, 0f, 2400f, 1600f), Paint(Paint.FILTER_BITMAP_FLAG)); drawCircle(1900f, 900f, 90f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(230, 60, 40) }) } }
        t("select a small thing") { val s = Ai.selectTaps(app, wide, listOf(PointF(1900f, 900f) to true)); var u = 0; var v = 0; val k = 2400f / s.width
            for (y in 0 until s.height) for (x in 0 until s.width) { val a = s.getPixel(x, y) and 255 > 127; val b = hypot(x * k - 1900.0, y * k - 900.0) <= 90; if (a && b) u++; if (a || b) v++ }
            say("   overlap with the true disc: ${"%.3f".format(u / v.toDouble())}"); assertTrue(u > v * 0.95) }
        val small = Bitmap.createScaledBitmap(cat, 224, 150, true)
        for (f in listOf(2, 4)) for (b in listOf(false, true)) t("enlarge ${f}x from 224x150, ${if (b) "best" else "quick"}") { val r = Ai.upscale(app, small, f, b)!!; assertEquals(224 * f, r.width); keep(r, "ai-enlarge-$f-${if (b) "best" else "quick"}") }
        // Every tool in a row: none may leave its working memory behind.
        assertTrue("the app still holds ${most / 1000} MB", most < 1_200_000)
    }

    // ---------- the app itself, by touch ----------

    private fun <T : Activity> open(c: Class<T>, f: Intent.() -> Unit): T { @Suppress("UNCHECKED_CAST") return ins.startActivitySync(Intent(app, c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply(f)).also { a ->
        // Something of the emulator's own on top would swallow every touch: say so at once instead of failing later for no clear reason.
        val end = SystemClock.elapsedRealtime() + 15_000; while (!a.hasWindowFocus() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100)
        if (!a.hasWindowFocus()) { shot("covered"); fail("another window covers the app") } } as T }
    private fun until(what: String, ms: Long = 60_000, f: () -> Boolean) { val end = SystemClock.elapsedRealtime() + ms; while (SystemClock.elapsedRealtime() < end) { var ok = false; ui { ok = f() }; if (ok) return; SystemClock.sleep(60) }; shot("stuck"); fail("waited too long for $what") }
    private fun find(v: View, text: String, start: Boolean = false): View? { if (v.visibility != View.VISIBLE) return null
        if ((v is TextView && (v.text.toString() == text || (start && v.text.startsWith(text)))) || v.contentDescription?.toString() == text) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i), text, start)?.let { return it }; return null }
    private fun press(a: Activity, text: String) { until("button $text") { find(a.window.decorView, text) != null }
        ui { var v: View? = find(a.window.decorView, text); while (v != null && !v.isClickable) v = v.parent as? View; v!!.performClick() }; ins.waitForIdleSync() }
    private fun at(v: View): IntArray { val p = IntArray(2); ui { v.getLocationOnScreen(p) }; return p }
    private fun send(e: MotionEvent) { ins.uiAutomation.injectInputEvent(e, true); e.recycle() }
    private fun drag(x0: Float, y0: Float, x1: Float, y1: Float, holdMs: Long = 0, steps: Int = 14) { val t = SystemClock.uptimeMillis()
        send(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x0, y0, 0).src()); SystemClock.sleep(holdMs + 12)
        for (i in 1..steps) { send(MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * i / steps, y0 + (y1 - y0) * i / steps, 0).src()); SystemClock.sleep(12) }
        send(MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x1, y1, 0).src()); ins.waitForIdleSync() }
    private fun MotionEvent.src() = apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
    private fun pinch(cx: Float, cy: Float, from: Float, to: Float) { val t = SystemClock.uptimeMillis()
        fun ev(a: Int, d: Float, n: Int): MotionEvent { val pr = Array(n) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }; val co = Array(n) { i -> MotionEvent.PointerCoords().apply { x = cx + if (i == 0) -d else d; y = cy; pressure = 1f; size = 1f } }
            return MotionEvent.obtain(t, SystemClock.uptimeMillis(), a, n, pr, co, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0) }
        send(ev(MotionEvent.ACTION_DOWN, from, 1)); send(ev(MotionEvent.ACTION_POINTER_DOWN or (1 shl 8), from, 2)); for (i in 1..12) { send(ev(MotionEvent.ACTION_MOVE, from + (to - from) * i / 12, 2)); SystemClock.sleep(14) }
        send(ev(MotionEvent.ACTION_POINTER_UP or (1 shl 8), to, 2)); send(ev(MotionEvent.ACTION_UP, to, 1)); ins.waitForIdleSync() }
    private fun slide(a: Activity, label: String, part: Float) { fun f(v: View): View? = if (v is Slide && v.contentDescription.startsWith(label + " ")) v else if (v is ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { f(v.getChildAt(it)) } else null
        until("slider $label") { f(a.window.decorView) != null }; val v = f(a.window.decorView)!!
        ui { v.requestRectangleOnScreen(android.graphics.Rect(0, 0, v.width, v.height), true) }; SystemClock.sleep(250)
        val p = at(v); val x = p[0] + v.width * 0.6f; drag(x, p[1] + v.height / 2f, x + v.width * part, p[1] + v.height / 2f) }

    private fun editor(img: String, tool: String): EditorActivity { val a = open(EditorActivity::class.java) { putExtra(EditorActivity.EXTRA_URI, assetUri(img)); putExtra(EditorActivity.EXTRA_TOOL, tool) }; settle(a); return a }
    /** What a person sees at once: things to touch, and how much of the screen is photo. */
    private fun count(a: Activity, name: String, photo: View?) { var n = 0; val s = android.graphics.Rect(); val names = ArrayList<String>()
        fun f(v: View) { if (!v.isShown) return; if ((v.isClickable || v is Slide) && v.getGlobalVisibleRect(s) && s.width() > 12 && s.height() > 12) { n++; names.add((v.contentDescription ?: (v as? TextView)?.text ?: "").toString().take(14)) }; if (v is ViewGroup) for (i in 0 until v.childCount) f(v.getChildAt(i)) }
        ins.waitForIdleSync(); ui { f(a.window.decorView); val w = a.window.decorView; say("controls on ${name}: $n; photo area ${photo?.let { it.width * 100 * it.height / (w.width * w.height) } ?: 0}% [${names.joinToString("|")}]") } }
    private fun settle(a: EditorActivity) { until("the editor") { a.view.image != null && a.view.isSettled }; SystemClock.sleep(250); until("the editor") { a.view.isSettled } }

    @Test fun e1_home() { models(); val a = open(MainActivity::class.java) {}; shot("01-home"); ui { a.finish() }
        // The same screen before the best-quality set is there.
        val f = Pack.file(app, Pack.BIREF); val away = File(app.cacheDir, "away"); if (f.renameTo(away)) { val b = open(MainActivity::class.java) {}; shot("01-home-everyday"); ui { b.finish() }; away.renameTo(f) } }

    @Test fun e2_looksAndAdjust() {
        val a = editor("china.jpg", "looks"); SystemClock.sleep(5000); shot("02-looks")
        press(a, "Teal and gold"); settle(a); SystemClock.sleep(1500); shot("03-look-applied")
        ui { assertEquals(1, a.view.pLayers.size); assertEquals("tealgold", a.view.pLayers[0].lookId) }
        slide(a, "Strength", -0.15f); settle(a); ui { assertTrue("strength ${a.view.pLayers[0].opacity}", a.view.pLayers[0].opacity < 255) }
        press(a, "Adjust"); settle(a); slide(a, "Shadows", 0.18f); settle(a); shot("04-adjust-light")
        ui { assertEquals(2, a.view.pLayers.size); assertTrue(a.view.pLayers[1].grade!![P.SHADOWS] > 0) }
        press(a, "Color"); shot("05-adjust-color"); press(a, "Curves"); shot("06-curves"); press(a, "Mixer"); shot("07-mixer"); press(a, "Grading"); shot("08-grading"); press(a, "Detail"); shot("09-detail"); press(a, "Effects"); shot("10-effects")
        press(a, "Undo"); settle(a); ui { assertEquals(1, a.view.pLayers.size) }; press(a, "Undo"); settle(a); ui { assertEquals(255, a.view.pLayers[0].opacity) }; press(a, "Undo"); settle(a); ui { assertEquals(0, a.view.pLayers.size) }
        press(a, "Redo"); settle(a); ui { assertEquals("tealgold", a.view.pLayers[0].lookId) }
        val p = at(a.view); pinch(p[0] + a.view.width / 2f, p[1] + a.view.height / 2f, 90f, 330f); settle(a); shot("11-zoomed"); var z = 0f; ui { z = a.view.zoom }; say("pinch zoom reached ${"%.1f".format(z)}x"); assertTrue(z > 2f)
        count(a, "Looks", a.view)
        ui { a.selectTool("adjust") }; count(a, "Adjust", a.view)
        press(a, "History"); shot("12-history"); count(a, "History", a.view); press(a, "Opened"); settle(a); ui { assertEquals(0, a.view.pLayers.size) }; press(a, "Shadows"); settle(a); ui { assertEquals(2, a.view.pLayers.size) }
        press(a, "Save"); until("the file size") { find(a.window.decorView, "The file will be", true) != null }; shot("13-save"); count(a, "Save", a.view); press(a, "Details, border, signature"); SystemClock.sleep(600); ui { find(a.window.decorView, "White")!!.let { it.requestRectangleOnScreen(android.graphics.Rect(0, 0, it.width, it.height * 3), true) } }; SystemClock.sleep(300); shot("14-save-more"); count(a, "Save, more", a.view)
        press(a, "White"); SystemClock.sleep(900); ui { a.finish() }
    }

    @Test fun e3_layers() {
        val a = editor("china.jpg", "layers"); shot("20-layers-empty")
        ui { a.addPhotos(listOf(asset("chelsea.png"))) }; settle(a); SystemClock.sleep(600); shot("21-layer-photo")
        val v = a.view; val p = at(v); var x0 = 0f; ui { x0 = v.pLayers[0].cx }
        var c = floatArrayOf(0f, 0f); ui { c = floatArrayOf(p[0] + v.toViewX(v.pLayers[0].cx), p[1] + v.toViewY(v.pLayers[0].cy)) }
        drag(c[0], c[1], c[0] + v.width * 0.16f, c[1] + v.height * 0.05f); settle(a); ui { assertTrue("the layer did not move", v.pLayers[0].cx > x0 + 20) }
        press(a, "Multiply"); settle(a); shot("22-multiply"); ui { assertEquals(Mode.MULTIPLY, v.pLayers[0].mode) }; press(a, "Normal"); settle(a)
        press(a, "Erase"); press(a, "Hide"); ui { v.brushRadiusImg = 45f; c = floatArrayOf(p[0] + v.toViewX(v.pLayers[0].cx), p[1] + v.toViewY(v.pLayers[0].cy)) }
        drag(c[0] - 150, c[1] - 30, c[0] + 60, c[1] - 30, steps = 24); settle(a); shot("23-mask-brush")
        ui { val m = v.pLayers[0].alphaMask!!; assertTrue("nothing was hidden", px(m).any { it and 255 < 30 }) }
        press(a, "Style"); slide(a, "Shadow", 0.2f); slide(a, "Outline", 0.12f); settle(a); shot("24-style"); ui { assertTrue(v.pLayers[0].shadow > 20 && v.pLayers[0].outline > 10) }
        press(a, "Place"); shot("25-place"); press(a, "Undo"); press(a, "Undo"); settle(a); ui { assertEquals(0, v.pLayers[0].shadow) }
        // Crop with layers on: nothing may shift against the photo.
        press(a, "Crop"); settle(a); shot("26-crop"); ui { v.frameTo(1f); v.cropAngle = 6f }; SystemClock.sleep(200); shot("27-straighten")
        count(a, "Crop", v); press(a, "Apply crop"); settle(a); shot("28-cropped"); ui { assertEquals(v.image!!.width, v.image!!.height); assertEquals(6f, v.pLayers[0].rotation, 0.1f) }
        // The crop tool opens on the whole photo again, with the frame where it was.
        press(a, "Crop"); until("the whole photo") { v.image!!.width > v.image!!.height }; settle(a); shot("28-crop-again"); ui { assertEquals(640, v.image!!.width); assertEquals(6f, v.cropAngle, 0.05f) }; press(a, "Layers"); settle(a); ui { assertEquals(v.image!!.width, v.image!!.height) }; count(a, "Layers", v)
        press(a, "Text"); ui { v.layers.add(TLayer("Beijing", 0.5f, 0.85f, 0.13f, Color.WHITE, 2)); v.selectedLayer = 0 }; ui { a.selectTool("text") }; settle(a); shot("29-text"); ui { a.finish() }
    }

    @Test fun f1_layersExactly() {
        val a = editor("china.jpg", "layers"); val v = a.view; val p = at(v)
        ui { a.addPhotos(listOf(asset("chelsea.png"), asset("coffee.png"), asset("flower.jpg"))) }; settle(a); SystemClock.sleep(600)
        ui { assertEquals(3, v.pLayers.size); v.pLayers.forEachIndexed { i, l -> l.scale = 120f / l.lw; l.cx = 110f + i * 190; l.cy = 120f + i * 47; l.rotation = if (i == 1) 20f else 0f }; v.selectedPLayer = 0; v.refresh(); a.selectTool("layers") }; settle(a)
        press(a, "Place"); settle(a); shot("90-place"); count(a, "Layers, place", v)
        // Type a number: the frame stands there, to a fraction of a pixel.
        fun type(button: String, value: String) { press(a, button); SystemClock.sleep(500); val u = ins.uiAutomation; val root = u.rootInActiveWindow; fun f(n: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? { if (n == null) return null; if (n.className == "android.widget.EditText") return n; for (i in 0 until n.childCount) f(n.getChild(i))?.let { return it }; return null }
            f(root)!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply { putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }); SystemClock.sleep(200); u.rootInActiveWindow.findAccessibilityNodeInfosByText("OK").first { it.isClickable }.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK); SystemClock.sleep(500); settle(a) }
        var name = ""; ui { fun f(x: View): String? = if (x is android.widget.TextView && x.text.startsWith("Left ")) x.text.toString() else if (x is ViewGroup) (0 until x.childCount).firstNotNullOfOrNull { f(x.getChildAt(it)) } else null
            name = f(a.window.decorView)!! }
        type(name, "37"); ui { assertEquals(37f, v.pLayers[0].frame().l, 0.01f) }
        press(a, "Undo"); settle(a); ui { assertEquals(110f, v.pLayers[0].cx, 0.01f) }
        // One press is one pixel; holding goes on, and one undo takes the whole hold back.
        press(a, "Right one pixel"); settle(a); ui { assertEquals(111f, v.pLayers[0].cx, 0.01f) }; press(a, "Turn right a little"); settle(a); ui { assertEquals(0.1f, v.pLayers[0].rotation, 0.001f) }; press(a, "Undo"); press(a, "Undo"); settle(a)
        var r = FloatArray(2); ui { val b = find(a.window.decorView, "Down one pixel")!!; b.requestRectangleOnScreen(android.graphics.Rect(0, 0, b.width, b.height), true); val q = IntArray(2); b.getLocationOnScreen(q); r = floatArrayOf(q[0] + b.width / 2f, q[1] + b.height / 2f) }; drag(r[0], r[1], r[0], r[1], holdMs = 1100, steps = 1); settle(a)
        var y = 0f; ui { y = v.pLayers[0].cy }; say("holding Down for a second moved the layer ${(y - 120).toInt()} pixels"); assertTrue(y > 122); press(a, "Undo"); settle(a); ui { assertEquals(120f, v.pLayers[0].cy, 0.01f) }
        // Three at once.
        press(a, "Pick more"); ui { val ids = v.pLayers.map { it.id }; v.picked.add(ids[1]); v.picked.add(ids[2]); v.refresh(); a.selectTool("layers") }
        ui { val ids = v.pLayers.map { it.id }; v.selectedPLayer = 0; v.picked.addAll(ids.drop(1)); assertEquals(3, v.together(v.pLayers[0]).size) }; press(a, "Place"); settle(a); shot("91-three-picked")
        press(a, "Top edges"); settle(a); ui { val t = v.pLayers.map { it.frame().t }; assertEquals(t[0], t[1], 0.02f); assertEquals(t[1], t[2], 0.02f) }
        press(a, "Even gaps across"); settle(a); ui { val f = v.pLayers.map { it.frame() }; assertEquals(f[1].l - f[0].r, f[2].l - f[1].r, 0.02f) }; shot("92-aligned"); count(a, "Layers, three picked", v)
        press(a, "Group"); settle(a); ui { val g = v.pLayers[0].group; assertTrue(g != 0L && v.pLayers.all { it.group == g }) }
        // Drag one of a group: all go the same way.
        var was = emptyList<Pair<Float, Float>>(); var c = FloatArray(2); ui { was = v.pLayers.map { it.cx to it.cy }; c = floatArrayOf(p[0] + v.toViewX(v.pLayers[1].cx), p[1] + v.toViewY(v.pLayers[1].cy)) }
        drag(c[0], c[1], c[0] + 30, c[1] + 160); settle(a); ui { val d = v.pLayers.mapIndexed { i, l -> l.cx - was[i].first to l.cy - was[i].second }; assertTrue("the group did not move", d[1].second > 20); for (q in d) { assertEquals(d[0].first, q.first, 0.01f); assertEquals(d[0].second, q.second, 0.01f) } }; shot("93-group-moved")
        // Groups outlive the draft file and undo.
        val before = v.pLayers.map { it.group }; press(a, "Ungroup"); settle(a); ui { assertTrue(v.pLayers.all { it.group == 0L }) }; press(a, "Undo"); settle(a); ui { assertEquals(before, v.pLayers.map { it.group }) }
        press(a, "To top"); settle(a); ui { assertEquals(2, v.selectedPLayer) }; press(a, "To bottom"); settle(a); ui { assertEquals(0, v.selectedPLayer); a.finish() }
    }

    @Test fun e4_removeCutoutSelect() {
        val ai = models(); val a = editor("china.jpg", "remove"); val v = a.view; val p = at(v)
        ui { v.brushRadiusImg = 20f }; var q = FloatArray(4); ui { q = floatArrayOf(p[0] + v.toViewX(405f), p[1] + v.toViewY(243f), p[0] + v.toViewX(500f), p[1] + v.toViewY(243f)) }
        drag(q[0], q[1], q[2], q[3]); shot("30-remove-paint"); val was = v.image; press(a, if (ai) "Remove it (AI)" else "Remove it"); until("the fill") { v.image !== was }; settle(a); shot("31-removed")
        if (ai) { ui { a.selectTool("mask") }; settle(a); press(a, "Object"); settle(a); ui { q = floatArrayOf(p[0] + v.toViewX(200f), p[1] + v.toViewY(170f)) }
            fun plate(): Plate? = v.pLayers.lastOrNull()?.mask?.parts?.get(0)?.plate
            fun part(): Double { val m = plate()!!; var n = 0; for (y in 0 until m.h) for (x in 0 until m.w) if (m.at(x, y) > 127) n++; return n * 100.0 / (m.w * m.h) }
            drag(q[0], q[1], q[0], q[1], steps = 1); until("the selection") { plate() != null }; SystemClock.sleep(600); shot("32-select")
            val sizes = listOf("Small part", "Larger part", "Whole thing").map { b -> val old = plate(); press(a, b); until(b) { plate() !== old }; SystemClock.sleep(400); part() }
            shot("32-select-whole"); say("one tap, three sizes: ${sizes.joinToString(", ") { "%.1f%%".format(it) }} of the picture"); assertTrue(sizes[0] <= sizes[1] + 0.5 && sizes[1] <= sizes[2] + 0.5 && sizes[2] > sizes[0])
            press(a, "Light"); settle(a); slide(a, "Exposure", 0.15f); settle(a); shot("33-adjust-selection")
            ui { a.selectTool("cutout") }; settle(a); press(a, "Subject"); until("the cut") { v.alphaMask != null }; settle(a); shot("34-cutout") }
        ui { a.selectTool("enlarge") }; shot("35-enlarge"); ui { a.finish() }
    }

    private fun penStroke(x0: Float, y0: Float, x1: Float, y1: Float, p0: Float, p1: Float, button: Boolean = false, palm: Boolean = false) { val t = SystemClock.uptimeMillis()
        fun ev(a: Int, k: Float, n: Int = 1): MotionEvent { val pr = Array(n) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = if (i == 0) MotionEvent.TOOL_TYPE_STYLUS else MotionEvent.TOOL_TYPE_FINGER } }
            val co = Array(n) { i -> MotionEvent.PointerCoords().apply { if (i == 0) { x = x0 + (x1 - x0) * k; y = y0 + (y1 - y0) * k; pressure = p0 + (p1 - p0) * k; size = 0.1f } else { x = x0 + 260 + 120 * k; y = y0 + 330 + 60 * k; pressure = 1f; size = 1f } } }
            return MotionEvent.obtain(t, SystemClock.uptimeMillis(), a, n, pr, co, 0, if (button) MotionEvent.BUTTON_STYLUS_PRIMARY else 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_STYLUS or android.view.InputDevice.SOURCE_TOUCHSCREEN, 0) }
        send(ev(MotionEvent.ACTION_DOWN, 0f)); if (palm) send(ev(MotionEvent.ACTION_POINTER_DOWN or (1 shl 8), 0.05f, 2))
        for (i in 1..20) { send(ev(MotionEvent.ACTION_MOVE, i / 20f, if (palm) 2 else 1)); SystemClock.sleep(9) }
        if (palm) send(ev(MotionEvent.ACTION_POINTER_UP or (1 shl 8), 1f, 2)); send(ev(MotionEvent.ACTION_UP, 1f)); ins.waitForIdleSync() }

    @Test fun e9_masksByTouchAndPen() {
        val a = editor("china.jpg", "mask"); val v = a.view; val p = at(v); shot("60-mask"); count(a, "Mask, new", v)
        fun q(x: Float, y: Float): FloatArray { var r = FloatArray(2); ui { r = floatArrayOf(p[0] + v.toViewX(x), p[1] + v.toViewY(y)) }; return r }
        fun part(i: Int = 0): Part { var r: Part? = null; ui { r = v.pLayers[v.selectedPLayer].mask!!.parts[i] }; return r!! }
        press(a, "Linear"); settle(a); shot("61-linear"); count(a, "Mask, gradient", v); val l0 = part().p
        var h = q(l0[2] * 640, l0[3] * 640); var g = q(l0[2] * 640 + 26, l0[3] * 640 - 70); drag(h[0], h[1], g[0], g[1]); settle(a); val l1 = part().p; assertTrue("the end did not follow", l1[2] > l0[2] + 0.025f); assertEquals(l0[0], l1[0], 1e-4f)
        press(a, "Undo"); settle(a); assertEquals(l0[2], part().p[2], 1e-4f); press(a, "Redo"); settle(a)
        press(a, "Light"); settle(a); slide(a, "Exposure", -0.2f); settle(a); shot("62-linear-light"); count(a, "Mask, light", v)
        var full: Bitmap? = null; ui { full = v.flatten() }; val x = px(asset("china.jpg")); val y = px(full!!); var low = 0; for (i in 640 * 390 until x.size) if (x[i] != y[i]) low++; assertEquals("the ground changed under a mask for the sky", 0, low); assertNotEquals(x[640 * 5 + 300], y[640 * 5 + 300])
        // A brush, first by finger.
        press(a, "New"); press(a, "Brush"); settle(a); ui { v.brushRadiusImg = 22f; v.brushSoft = 0.3f }; h = q(120f, 200f); g = q(300f, 200f); drag(h[0], h[1], g[0], g[1], steps = 24); settle(a); shot("63-brush"); count(a, "Mask, brush", v)
        fun wide(px: Int): Int { val m = part().plate!!; val k = m.w / 640f; return ((0 until m.h).count { m.at((px * k).toInt(), it) > 127 } / k).toInt() }
        val finger = wide(200); assertTrue("finger painted $finger px", finger in 28..48)
        // Then by pen: pressed from light to hard, with a palm resting beside it.
        val before = part().plate!!; var z0 = 0f; ui { z0 = v.zoom }; h = q(340f, 260f); g = q(600f, 260f); penStroke(h[0], h[1], g[0], g[1], 0.05f, 1f, palm = true); settle(a); shot("64-pen")
        fun wideAt(px: Int, y0: Int, y1: Int): Int { val m = part().plate!!; val k = m.w / 640f; return (((y0 * k).toInt() until (y1 * k).toInt()).count { m.at((px * k).toInt(), it) > 127 } / k).toInt() }
        val thin = wideAt(365, 215, 305); val thick = wideAt(575, 215, 305); var z1 = 0f; ui { z1 = v.zoom }; say("pen: $thin px wide where it was light, $thick px where it pressed; finger $finger px; the palm changed nothing: zoom $z0 to $z1"); assertTrue(thick > thin + 8); assertEquals(z0, z1, 1e-3f)
        val m = part().plate!!; val k = m.w / 640f; assertEquals("the palm painted", 0, m.at((520 * k).toInt(), (400 * k).toInt()))
        // The side button takes away.
        h = q(400f, 260f); g = q(560f, 260f); penStroke(h[0], h[1], g[0], g[1], 1f, 1f, button = true); settle(a); assertEquals("the button did not erase", 0, wideAt(480, 235, 285)); assertNotSame(before, part().plate)
        // Now fingers move the photo and do not paint.
        val was = part().plate; pinch(p[0] + v.width / 2f, p[1] + v.height / 2f, 90f, 260f); settle(a); h = q(300f, 300f); drag(h[0], h[1], h[0] - 90, h[1] - 60); settle(a); assertSame("a finger painted after the pen", was, part().plate); shot("65-pen-then-finger")
        press(a, "Fingers paint too"); h = q(320f, 330f); drag(h[0], h[1], h[0] + 60, h[1]); settle(a); assertNotSame(was, part().plate)
        // Pieces: a color, taken away from a radial.
        press(a, "New"); press(a, "Radial"); settle(a); shot("66-radial"); press(a, "Subtract"); shot("67-subtract"); press(a, "Color"); settle(a); ui { v.resetZoom() }; settle(a); h = q(600f, 60f); drag(h[0], h[1], h[0], h[1], steps = 1); settle(a); assertEquals(4, part(1).p.size); shot("68-color"); count(a, "Mask, two pieces", v)
        if (models()) { press(a, "New"); press(a, "Sky"); until("the sky") { v.pLayers.any { it.name == "Sky" } }; SystemClock.sleep(500); shot("69-sky-found"); slide(a, "Exposure", -0.12f); settle(a); SystemClock.sleep(1300); shot("70-sky-darker") }
        press(a, "More"); SystemClock.sleep(400); shot("71-mask-more"); ui { a.finish() }
    }

    @Test fun e5_collage() {
        val u = listOf("china.jpg", "flower.jpg", "coffee.png", "chelsea.png").map { assetUri(it) }
        val a = open(CollageActivity::class.java) { putExtra(CollageActivity.EXTRA_URIS, (u + u.take(1)).toTypedArray()) }
        until("the collage") { a.state != null }; SystemClock.sleep(500); shot("40-collage")
        val v = a.page; val p = at(v); val s0 = a.state!!
        // Move the first divider.
        var pt = FloatArray(2); ui { val s = a.state!!; val w: Float; val h: Float; if (v.width / s.shape <= v.height) { w = v.width.toFloat(); h = w / s.shape } else { h = v.height.toFloat(); w = h * s.shape }
            val u0 = minOf(w, h) / 1000f; val q = Mosaic.seams(Mosaic.parse(s.layout), w, h, s.gap * u0, s.margin * u0)[0]; val ox = p[0] + (v.width - w) / 2; val oy = p[1] + (v.height - h) / 2
            pt = if (q.split.row) floatArrayOf(ox + q.at, oy + q.area.t + q.area.h * 0.3f, 1f, 0f) else floatArrayOf(ox + q.area.l + q.area.w * 0.3f, oy + q.at, 0f, 1f) }
        drag(pt[0], pt[1], pt[0] + pt[2] * 110, pt[1] + pt[3] * 110); SystemClock.sleep(300); shot("41-divider"); assertNotEquals("the divider did not move", s0.layout, a.state!!.layout)
        press(a, "Style"); slide(a, "Round corners", 0.08f); slide(a, "Gaps", 0.1f); shot("42-style"); assertTrue(a.state!!.round > 0)
        press(a, "Ground"); press(a, "Use a soft photo"); SystemClock.sleep(400); shot("43-ground")
        press(a, "Undo"); assertFalse(a.state!!.blurGround); press(a, "Redo"); assertTrue(a.state!!.blurGround)
        // Hold and drop swaps two photos.
        val order = a.state!!.spots.map { it.photo }; drag(p[0] + v.width * 0.25f, p[1] + v.height * 0.2f, p[0] + v.width * 0.75f, p[1] + v.height * 0.82f, holdMs = 520); SystemClock.sleep(300); val o2 = a.state!!.spots.map { it.photo }
        shot("44-swapped"); assertNotEquals("nothing was swapped", order, o2); assertEquals(order.sorted(), o2.sorted())
        press(a, "Photo"); SystemClock.sleep(2500); press(a, "Red filter"); press(a, "This look on every photo"); SystemClock.sleep(2500); shot("45-looks")
        val out = CollageArt.render(a.state!!, a.photos, 2400, null); keep(Bitmap.createScaledBitmap(out, 1200, 1200 * out.height / out.width, true), "collage-export"); ui { a.finish() }
    }

    @Test fun e6_collageSheet() {
        // Every count from 2 to 12, one page each, to judge the layouts by eye.
        val b = listOf("china.jpg", "flower.jpg", "coffee.png", "chelsea.png").map { asset(it) }; val o = Bitmap.createBitmap(4 * 410, 3 * 410, Bitmap.Config.ARGB_8888); val c = Canvas(o); c.drawColor(Color.rgb(40, 40, 44))
        for (n in 2..12) { val ph = (0 until n).map { b[it % 4] }; val (l, r) = Mosaic.best(ph.map { it.width / it.height.toFloat() }, 1f); val s = CollageState(l, r.map { val f = CollageArt.interest(ph[it]); Spot(it, 1f, f.x, f.y) }, round = if (n % 2 == 0) 12 else 0, slant = if (n == 3) 40 else 0, shadow = if (n % 3 == 0) 50 else 0, ground = if (n % 2 == 0) Color.WHITE else Color.rgb(16, 15, 19))
            c.drawBitmap(CollageArt.render(s, ph, 400, null), ((n - 2) % 4) * 410f + 5, ((n - 2) / 4) * 410f + 5, null) }
        keep(o, "collage-2-to-12")
        // 1.4.0 beside now, from the same pictures.
        val ph = listOf(b[0], b[3], b[1], b[2], b[0], b[3], b[1]); val best = Mosaic.best(ph.map { it.width / it.height.toFloat() }, 1f)
        val looks = listOf(null, "harbor", null, "goldenhour", "silver", null, "tealgold")
        val s = CollageState(best.first, best.second.map { val f = CollageArt.interest(ph[it]); Spot(it, 1f, f.x, f.y, look = looks[it]) }, gap = 20, margin = 34, round = 16, shadow = 40, blurGround = true)
        // As the collage screen does it: each photo is developed with its own look before the page is drawn.
        val shown = ph.toMutableList(); for (sp in s.spots) sp.look?.let { shown[sp.photo] = Develops.whole(ph[sp.photo], Looks.byId(it)!!.grade) }
        val two = Bitmap.createBitmap(2020, 1000, Bitmap.Config.ARGB_8888); Canvas(two).apply { drawColor(Color.rgb(40, 40, 44)); drawBitmap(Old140.collage(b, 1000, 16, Color.WHITE), 0f, 0f, null); drawBitmap(CollageArt.render(s, shown, 1000, CollageArt.backdrop(b[1])), 1020f, 0f, null) }
        keep(two, "collage-old-new")
    }

    @Test fun e7_batch() {
        val u = listOf("china.jpg", "flower.jpg", "coffee.png", "chelsea.png").map { assetUri(it) }; val all = (0 until 12).map { u[it % 4] }
        val a = open(BatchActivity::class.java) { putExtra(BatchActivity.EXTRA_URIS, all.toTypedArray()) }; until("the batch") { find(a.window.decorView, "12 photos") != null }; SystemClock.sleep(2500); shot("50-batch")
        press(a, "Harbor 400"); SystemClock.sleep(3500); shot("51-batch-look"); press(a, "Shape"); press(a, "4:5"); SystemClock.sleep(2500); shot("52-batch-shape")
        // One photo of the batch goes its own way: another look, another file.
        press(a, "2"); press(a, "Look"); press(a, "Silver"); press(a, "File"); press(a, "PNG"); SystemClock.sleep(1500); shot("52-batch-one"); count(a, "Batch, one photo", null); press(a, "2"); count(a, "Batch", null)
        ui { assertEquals(Photos.Format.JPEG, a.plan.format) }
        fun count(): Int = app.contentResolver.query(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf("_id"), "_display_name LIKE 'Candor_%'", null, null)!!.use { it.count }
        val n0 = count(); val t = SystemClock.elapsedRealtime(); press(a, "Save all"); val end = t + 120_000; while (count() < n0 + 12 && SystemClock.elapsedRealtime() < end) SystemClock.sleep(200)
        val got = count() - n0; say("batch: $got of 12 photos saved in ${SystemClock.elapsedRealtime() - t} ms (640 px test photos)"); SystemClock.sleep(800); shot("53-batch-saved"); assertEquals(12, got)
        app.contentResolver.query(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf("_display_name"), "_display_name LIKE 'Candor_%'", null, "_id DESC")!!.use { c -> val n = (0 until 12).map { c.moveToNext(); c.getString(0) }; assertEquals(n.toString(), 1, n.count { it.endsWith("_002.png") }); assertEquals(11, n.count { it.endsWith(".jpg") }) }; ui { a.finish() }
    }

    @Test fun e8_exportIsWhatWasEdited() {
        val b = asset("coffee.png"); val s = Scene(b, stack(b)); val f = Compositor.full(s); val uri = Photos.save(app, f, "Candor_test_${System.currentTimeMillis()}", Photos.Format.PNG)!!.uri
        val back = Photos.decode(app, uri)!!; assertTrue("the saved PNG differs from the edit", back.sameAs(f) || px(back).contentEquals(px(f))); app.contentResolver.delete(uri, null, null)
        // Rotated camera files come in upright.
        val m = Photos.orientation(android.media.ExifInterface.ORIENTATION_ROTATE_90); val p = floatArrayOf(1f, 0f); m.mapPoints(p); assertEquals(0f, p[0], 1e-3f); assertEquals(1f, p[1], 1e-3f)
        val l = Photos.decode(app, Uri.fromFile(jpeg("wide.jpg", big(6000, 3000), 90)))!!; val most = Photos.limit(app)
        say("a 6000x3000 photo opens at ${l.width}x${l.height}; this machine's limit is ${most / 1_000_000} megapixels (until 1.4.0: 4096x2048)")
        assertTrue(l.width.toLong() * l.height > minOf(18_000_000L, most) * 0.99)
    }

    @Test fun f1_exportChoices() {
        val src = jpeg("camera.jpg", big(1500, 1000)); android.media.ExifInterface(src.absolutePath).apply { setAttribute("Make", "TestCam"); setAttribute("Model", "T-1"); setAttribute("FNumber", "2.8"); setAttribute("DateTimeOriginal", "2026:01:02 03:04:05"); setAttribute("Orientation", "6")
            setAttribute("GPSLatitude", "12/1,8/1,0/1"); setAttribute("GPSLatitudeRef", "N"); setAttribute("GPSLongitude", "86/1,15/1,0/1"); setAttribute("GPSLongitudeRef", "W"); saveAttributes() }
        val b = Photos.decode(app, Uri.fromFile(src))!!; assertEquals(1000, b.width); assertTrue(Photos.hasDetails(app, Uri.fromFile(src)))
        val made = ArrayList<Uri>()
        for (f in Photos.Format.values()) for (d in listOf(Out.KEEP, Out.NO_PLACE, Out.NONE)) { val o = Out(f, 1080, 90, d); val r = Exports.finish(b, o); assertEquals(1080, r.height); assertEquals(720, r.width)
            val said = Exports.bytes(r, o); val u = Photos.save(app, r, "Candor_x_${System.nanoTime()}", f, 90, if (d == Out.NONE) null else Photos.Details(Uri.fromFile(src), d == Out.KEEP))!!; made.add(u.uri)
            val t = File(app.cacheDir, "back"); app.contentResolver.openInputStream(u.uri)!!.use { i -> t.outputStream().use { i.copyTo(it) } }; val e = android.media.ExifInterface(t.absolutePath)
            say("export ${f.label}, details ${listOf("kept", "without the place", "removed")[d]}: said $said bytes before saving, file ${t.length()}; camera ${e.getAttribute("Model")}, place ${e.getAttribute("GPSLatitude") != null}, details written ${u.details}")
            assertTrue("size", abs(t.length() - said) < 3000); if (d == Out.NONE) assertNull(e.getAttribute("Model"))
            if (d != Out.KEEP) assertNull(e.getAttribute("GPSLatitude"))
            if (d != Out.NONE && f == Photos.Format.JPEG) { assertEquals("T-1", e.getAttribute("Model")); assertEquals(d == Out.KEEP, e.getAttribute("GPSLatitude") != null) }
            assertEquals("upright once, not twice", 720, Photos.decode(app, u.uri)!!.width) }
        made.forEach { app.contentResolver.delete(it, null, null) }
        // The size said for each quality is the size of a real file.
        say("sizes at full size, ${b.width}x${b.height}: " + listOf(60, 80, 90, 95, 100).joinToString(", ") { q -> "JPEG $q ${Exports.words(Exports.bytes(b, Out(Photos.Format.JPEG, 0, q)))}" } + ", PNG ${Exports.words(Exports.bytes(b, Out(Photos.Format.PNG)))}, WebP 90 ${Exports.words(Exports.bytes(b, Out(Photos.Format.WEBP, 0, 90)))}")
        val w = Exports.finish(b, Out(Photos.Format.PNG, 1080, 95, Out.KEEP, 1, 6, "Candor test")); assertEquals(Color.WHITE, w.getPixel(5, 5)); assertEquals(1080, w.height); keep(w, "export-border-signature")
        // Color detail in JPEG: thin red and blue lines.
        val c = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888); for (y in 0 until 400) for (x in 0 until 400) c.setPixel(x, y, if (x % 2 == 0) Color.rgb(200, 60, 60) else Color.rgb(60, 60, 200))
        for (q in listOf(95, 100)) { val f = File(app.cacheDir, "own.jpg"); f.outputStream().use { Photos.encode(c, Photos.Format.JPEG, q, it) }; val own = mean(c, BitmapFactory.decodeFile(f.absolutePath)); say("JPEG $q on one-pixel red and blue lines, average error: Android's writer ${"%.1f".format(mean(c, BitmapFactory.decodeFile(jpeg("lines.jpg", c, q).absolutePath)))} levels, Candor's $own"); assertTrue(own < 2) }
        val w12 = big(4000, 3000); val t0 = SystemClock.elapsedRealtime(); val n0 = Exports.bytes(w12, Out()); val t1 = SystemClock.elapsedRealtime(); val n1 = jpeg("lines.jpg", w12, 95).length(); say("writing a 12 MP JPEG 95: ${t1 - t0} ms and ${n0 / 1000} KB with full color, Android's writer ${SystemClock.elapsedRealtime() - t1} ms and ${n1 / 1000} KB")
    }

    @Test fun f2_ownExportLeadsBackToItsDraft() {
        val id = "1700000000003"; val dir = File(Drafts.root(app), id).apply { deleteRecursively(); mkdirs() }; val b = asset("china.jpg"); val sh = Shelf(dir, app)
        Drafts.save(sh, EditorState(Ground(b), emptyList(), emptyList(), -1), History(File(app.cacheDir, "h8").apply { mkdirs() }, 1L shl 30), emptyList())
        val r = Photos.save(app, b, "Candor_own_${System.currentTimeMillis()}", Photos.Format.JPEG)!!; assertNull(Drafts.ofExport(app, r.uri)); Drafts.noteExport(dir, r.bytes, r.sha)
        assertEquals(id, Drafts.ofExport(app, r.uri)!!.id); assertNull(Drafts.ofExport(app, Uri.parse(assetUri("flower.jpg")))); app.contentResolver.delete(r.uri, null, null); Drafts.delete(Drafts.Draft(id, dir, 0))
    }

    // ---------- looks and settings ----------

    @Test fun g1_kits() {
        val china = asset("china.jpg"); val cat = asset("chelsea.png")
        val sky = PLayer(1, "Sky", Drafts.BLANK, Drafts.BLANK, null, 320f, 213f, 1f, 0f, kind = Kind.ADJUST, grade = Grade.of(P.EXPOSURE to -40), lw = 640, lh = 427).apply { mask = MaskSet(listOf(Part(By.SKY, plate = PLayer.plateOf(china), p = floatArrayOf(0f)))) }
        val hand = PLayer(2, "By hand", Drafts.BLANK, Drafts.BLANK, null, 320f, 213f, 1f, 0f, kind = Kind.ADJUST, grade = Grade.of(P.EXPOSURE to 40), lw = 640, lh = 427).apply { mask = MaskSet(listOf(Part(By.BRUSH, plate = PLayer.plateOf(china), p = floatArrayOf(0f)))) }
        val line = PLayer(3, "Linear", Drafts.BLANK, Drafts.BLANK, null, 320f, 213f, 1f, 0f, kind = Kind.ADJUST, grade = Grade.of(P.TEMP to 40), lw = 640, lh = 427).apply { mask = MaskSet(listOf(Part(By.LINEAR, p = floatArrayOf(.5f, .1f, .5f, .5f)))) }
        val g = Grade.of(P.EXPOSURE to 12, P.TEMP to 30, P.GRAIN to 40, P.GRAIN_SIZE to 60).apply { spots = listOf(Grade.Spot(.6f, .1f, 40f, sat = 50f)); curves[0] = listOf(Grade.Pt(0f, .1f), Grade.Pt(1f, .9f)) }
        val k = Kits.of(listOf(adjust(china, g), sky, hand, line), Share.values().toSet() - Share.LIGHT, true); assertEquals(4, k.length())
        val r = Kits.lay(app, k, cat, null, find = false); assertEquals(listOf(P.TEMP to 30f, P.EXPOSURE to 0f), listOf(P.TEMP to r.layers[0].grade!![P.TEMP], P.EXPOSURE to r.layers[0].grade!![P.EXPOSURE])); assertEquals(g.spots, r.layers[0].grade!!.spots); assertEquals(g.curves[0], r.layers[0].grade!!.curves[0]); assertEquals(2, r.layers.size); assertEquals(cat.width, r.layers[1].lw)
        if (models()) { val f = Kits.lay(app, k, china, null); assertEquals(3, f.layers.size); assertEquals(1, f.left.size); val pl = f.layers.first { it.name == "Sky" }.mask!!.parts[0].plate!!; assertTrue("the sky was not found again", pl.sample(.05f, .05f) > .9f && pl.sample(.3f, .4f) < .1f)
            val none = Kits.lay(app, k, asset("flower.jpg"), null); assertEquals(2, none.layers.size); say("a copied edit on a photo without sky: ${none.left}") }
        // The file for another phone, and back.
        val cube = Cubes.keep(app, "Test table", "LUT_3D_SIZE 2\n0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n0.9 0.9 0.9\n"); val t = Kits.export(app, listOf(com.oscarvelz.candor.engine.Look("a", "One", "Trips", g.copy().also { it.cube = cube }), com.oscarvelz.candor.engine.Look("b", "Two", "Trips", Grade(), k.toString())))
        val back = Kits.import(app, t); assertEquals(listOf("One", "Two"), back.map { it.name }); assertEquals("Trips", back[0].family); assertEquals(30f, back[0].grade[P.TEMP], 0f); assertTrue(back[0].grade.cube != null && back[0].grade.cube!!.id != cube.id); assertEquals(4, org.json.JSONArray(back[1].kit!!).length())
        for (bad in listOf("", "{}", "{\"candor\":2}", "[1,2]")) try { Kits.import(app, bad); fail("read $bad") } catch (e: Exception) { }
        // A preset written by hand in the two formats Adobe uses.
        val x = Kits.xmp("""<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF><rdf:Description crs:PresetType="Normal" crs:Exposure2012="+1.10" crs:Contrast2012="-20" crs:Vibrance="+15" crs:HueAdjustmentRed="+10" crs:SaturationAdjustmentBlue="-30" crs:SplitToningShadowHue="220" crs:SplitToningShadowSaturation="25" crs:PostCropVignetteAmount="-18" crs:PostCropVignetteMidpoint="35" crs:GrainAmount="22" crs:ConvertToGrayscale="False" crs:ParametricLights="+12"><crs:Name><rdf:Alt><rdf:li xml:lang="x-default">Warm &amp; soft</rdf:li></rdf:Alt></crs:Name><crs:ToneCurvePV2012><rdf:Seq><rdf:li>0, 20</rdf:li><rdf:li>128, 134</rdf:li><rdf:li>255, 240</rdf:li></rdf:Seq></crs:ToneCurvePV2012></rdf:Description></rdf:RDF></x:xmpmeta>""", "file")
        say("a hand-written XMP preset: ${x.name}, exposure ${x.grade[P.EXPOSURE]}, shadow hue ${x.grade[P.SH_HUE]}, left out ${x.left}"); assertEquals("Warm & soft", x.name); assertEquals(50f, x.grade[P.EXPOSURE], .1f); assertEquals(-20f, x.grade[P.CONTRAST], 0f); assertEquals(10f, x.grade.mix[0], 0f); assertEquals(-30f, x.grade.mix[16], 0f); assertTrue(x.grade[P.SH_HUE] in 225f..285f); assertEquals(35f, x.grade[P.VIG_MID], 0f); assertEquals(3, x.grade.curves[0].size); assertEquals(listOf("region curve"), x.left)
        val y = Kits.xmp("s = {\n id = \"x\",\n title = \"Old one\",\n value = {\n settings = {\n Clarity2012 = 25,\n Saturation = -100,\n ToneCurvePV2012 = {\n 0,\n 0,\n 100,\n 120,\n 255,\n 255,\n },\n },\n },\n}\n", "file"); assertEquals("Old one", y.name); assertEquals(25f, y.grade[P.CLARITY], 0f); assertEquals(-100f, y.grade[P.SATURATION], 0f); assertEquals(3, y.grade.curves[0].size)
    }

    @Test fun g2_looksByTouch() {
        val a = editor("china.jpg", "adjust"); val v = a.view; val p = at(v)
        press(a, "Mixer"); press(a, "Pick a color from the photo"); SystemClock.sleep(300); var q = FloatArray(2); ui { q = floatArrayOf(p[0] + v.toViewX(200f), p[1] + v.toViewY(330f)) }; drag(q[0], q[1], q[0], q[1], steps = 1)
        until("the picked color") { v.pLayers.lastOrNull()?.grade?.spots?.size == 1 }; val before = v.image; slide(a, "Picked hue", 0.25f); settle(a); shot("a0-picked-color"); count(a, "Mixer, picked color", v); ui { assertTrue(v.pLayers.last().grade!!.spots[0].hue > 30) }
        press(a, "Grading"); press(a, "Shadows"); slide(a, "Shadow strength", 0.2f); slide(a, "Shadow light", -0.1f); settle(a); shot("a1-grading"); count(a, "Grading", v)
        press(a, "Effects"); slide(a, "Vignette", -0.2f); settle(a); shot("a2-vignette"); count(a, "Effects, vignette in use", v); slide(a, "Midpoint", -0.1f); settle(a); ui { assertTrue(v.pLayers.last().grade!![P.VIG_MID] < 45f) }
        press(a, "Color"); press(a, "Black and white"); settle(a); shot("a3-mono"); press(a, "Back to color"); settle(a)
        press(a, "Looks"); press(a, "More"); SystemClock.sleep(500); shot("a4-menu"); tapText("Save this edit as a look"); SystemClock.sleep(500); shot("a5-save"); tapText("Save"); SystemClock.sleep(900); settle(a); shot("a6-saved"); assertTrue(Recipes.mine(app).any { it.name == "My look" && it.grade.hasSpots })
        press(a, "More"); SystemClock.sleep(400); tapText("Copy these settings"); SystemClock.sleep(500); tapText("Copy"); SystemClock.sleep(500); val was = v.pLayers.last().grade!!; ui { a.finish() }
        val b = editor("coffee.png", "looks"); press(b, "More"); SystemClock.sleep(400); tapText("Paste settings"); SystemClock.sleep(500); settle(b); shot("a7-pasted"); ui { assertEquals(was, b.view.pLayers.last().grade) }; press(b, "Undo"); settle(b); ui { assertEquals(0, b.view.pLayers.size); b.finish() }
        // In a batch too.
        val out = Batch.run(app, asset("flower.jpg"), BatchPlan(kit = Kits.copied(app).toString(), look = Grade())); assertTrue(!out.sameAs(asset("flower.jpg"))); Recipes.mine(app).filter { it.name == "My look" }.forEach { Recipes.forget(app, it.id) }
    }

    @Test fun h2_healAndClone() {
        val a = editor("flower.jpg", "remove"); val v = a.view; val p = at(v); press(a, "Heal"); settle(a); ui { v.brushRadiusImg = 14f }; val b0 = v.image!!
        fun q(x: Float, y: Float): FloatArray { var r = FloatArray(2); ui { r = floatArrayOf(p[0] + v.toViewX(x), p[1] + v.toViewY(y)) }; return r }
        val c = q(500f, 200f); drag(c[0], c[1], c[0] + 12, c[1] + 6, steps = 4); until("the healing") { v.image !== b0 && !v.maskHasPaint() }; settle(a); shot("c0-heal"); count(a, "Heal", v); val b1 = v.image!!; assertEquals(b0.getPixel(100, 100), b1.getPixel(100, 100)); assertEquals("a pixel far from the brush changed", b0.getPixel(310, 210), b1.getPixel(310, 210))
        // Clone: a petal copied onto the leaves, exactly.
        press(a, "Clone"); settle(a); press(a, "Choose the source"); SystemClock.sleep(300); val s = q(310f, 210f); drag(s[0], s[1], s[0], s[1], steps = 1); until("the source") { v.copyFrom != null }; val from = v.copyFrom!!; ui { v.brushSoft = 0f; v.brushRadiusImg = 14f }; val d = q(540f, 330f); drag(d[0], d[1], d[0] + 2, d[1], steps = 2); until("the clone") { v.image !== b1 && !v.maskHasPaint() }; settle(a); shot("c1-clone")
        val o = v.copyShift!!; val x = 541; val y = 330; val w = b1.getPixel(Math.round(x + o.x), Math.round(y + o.y)); val g = v.image!!.getPixel(x, y); say("cloned pixel ${Integer.toHexString(g)}, its source ${Integer.toHexString(w)}, source at ${from.x.toInt()}, ${from.y.toInt()}"); assertTrue(abs(Color.red(w) - Color.red(g)) <= 1 && abs(Color.green(w) - Color.green(g)) <= 1 && abs(Color.blue(w) - Color.blue(g)) <= 1)
        press(a, "Undo"); settle(a); press(a, "Undo"); settle(a); ui { assertTrue(v.image!!.sameAs(b0)); a.finish() }
    }

    /** Press a word in a dialog, as a person would find it. */
    private fun tapText(t: String) { val end = SystemClock.elapsedRealtime() + 8000
        while (SystemClock.elapsedRealtime() < end) { ins.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(t)?.firstOrNull { it.text?.toString().equals(t, true) }?.let { var n: android.view.accessibility.AccessibilityNodeInfo? = it; while (n != null && !n.isClickable) n = n.parent; if (n != null) { n.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK); ins.waitForIdleSync(); return } }; SystemClock.sleep(150) }
        shot("stuck"); fail("no $t to press") }

    // ---------- the lamp, distance, another photo's colors ----------

    @Test fun h1_lampDistanceMatch() {
        val ai = models(); val a = editor("flower.jpg", "mask"); val v = a.view; val p = at(v); shot("b0-kinds"); count(a, "Mask, new", v); if (!ai) { ui { a.finish() }; return }
        val f0 = Compositor.full(v.scene()!!); val t = SystemClock.elapsedRealtime(); press(a, "Lamp"); until("the lamp") { v.pLayers.lastOrNull()?.mask?.parts?.firstOrNull()?.by == By.LAMP }; settle(a); say("AI lamp placed after ${SystemClock.elapsedRealtime() - t} ms"); shot("b1-lamp"); count(a, "Mask, lamp", v)
        fun q(x: Float, y: Float): FloatArray { var r = FloatArray(2); ui { r = floatArrayOf(p[0] + v.toViewX(x), p[1] + v.toViewY(y)) }; return r }
        var one: Plate? = null; ui { one = v.pLayers.last().mask!!.parts[0].plate }; val w = v.image!!.width; val h = v.image!!.height; val s = max(w, h).toFloat(); val k = q(w * 0.72f * (w / s) / (w / s), h * 0.28f); val to = q(w * 0.18f, h * 0.3f)
        drag(k[0], k[1], to[0], to[1]); until("the new light") { v.pLayers.last().mask!!.parts[0].plate !== one }; SystemClock.sleep(700); settle(a); shot("b2-lamp-left"); val left = Compositor.full(v.scene()!!); keep(left, "lamp-left")
        ui { val m = v.pLayers.last().mask!!.parts[0]; assertTrue("the lamp did not move: ${m.p.toList()}", m.p[0] < 0.4f); assertTrue(m.plate!!.sample(.25f, .3f) > m.plate!!.sample(.9f, .8f)) }; assertFalse(left.sameAs(f0))
        val r0 = Compositor.full(v.scene()!!); slide(a, "Darken the rest", 0.25f); settle(a); shot("b2-room-dark"); val r1 = Compositor.full(v.scene()!!); keep(r1, "lamp-room"); ui { assertEquals(2, v.pLayers.size); assertEquals("Lamp", v.pLayers[v.selectedPLayer].name) }; assertTrue(Color.green(r1.getPixel(600, 400)) < Color.green(r0.getPixel(600, 400)))
        for (i in 0 until 8) { slide(a, "Shadows", if (i % 2 == 0) 0.1f else -0.1f) }; settle(a)
        press(a, "New"); press(a, "Distance"); until("the distances") { v.pLayers.last().mask!!.parts[0].by == By.DISTANCE }; settle(a); shot("b3-distance"); count(a, "Mask, distance", v)
        ui { val m = v.pLayers.last().mask!!.parts[0].plate!!; say("   distance: flower ${m.sample(.48f, .5f)}, leaves behind ${m.sample(.9f, .12f)}"); assertTrue(m.sample(.48f, .5f) < .3f && m.sample(.9f, .12f) > .5f); a.selectTool("mask") }
        // The panel steps aside.
        val h0 = v.height; press(a, "Mask"); SystemClock.sleep(400); settle(a); shot("b4-room-for-the-photo"); val h1 = v.height; say("the photo area grows from $h0 to $h1 pixels high of ${a.window.decorView.height}"); assertTrue(h1 > h0 * 1.5f); press(a, "Mask"); SystemClock.sleep(300); assertEquals(h0, v.height)
        // Another photo's colors.
        press(a, "Looks"); settle(a); val m0 = apart(Compositor.full(v.scene()!!), asset("coffee.png")); a.runOnUiThread { a.matchTo(Uri.parse(assetUri("coffee.png"))) }; until("the match") { v.pLayers.lastOrNull()?.lookId == "match" }; settle(a); shot("b5-matched"); ui { v.pLayers.last().opacity = 255 }; val m1 = apart(Compositor.full(v.scene()!!), asset("coffee.png")); say("matched to another photo: $m0 apart before, $m1 after"); assertTrue(m1 < m0 * .8f); ui { a.finish() }
    }
    private fun apart(a: Bitmap, b: Bitmap) = com.oscarvelz.candor.engine.Match.apart(px(Bitmap.createScaledBitmap(a, 300, 200, true)), px(Bitmap.createScaledBitmap(b, 300, 200, true)))

    // ---------- RAW ----------

    /** Two photos from the space station, public domain as NASA's work, from the test files of the rawpy project. */
    private fun nef(n: String): File { val f = File(app.cacheDir, n); if (!f.exists() || f.length() < 1_000_000) java.net.URL("https://raw.githubusercontent.com/letmaik/rawpy/728a5aaee1e01a6e65cbc14885fc0e9d4fc47986/test/$n").openStream().use { i -> f.outputStream().use { i.copyTo(it) } }; return f }

    @Test fun r1_rawFile() {
        for (n in listOf("iss030e122639.NEF", "iss042e297200.NEF")) { val f = nef(n); val u = Uri.fromFile(f); val sha = Pack.sha256(f); assertTrue(Raw.isRaw(app, u)); assertFalse(Raw.isRaw(app, Uri.parse(assetUri("china.jpg"))))
            val m0 = Debug.getNativeHeapAllocatedSize() / 1_000_000; val t = SystemClock.elapsedRealtime(); val r = RawFile(app, f); val d = r.start(); val t1 = SystemClock.elapsedRealtime(); val b = r.develop(d); val t2 = SystemClock.elapsedRealtime()
            say("RAW ${r.model}, ISO ${r.iso}, ${r.bits} bit: ${b.width}x${b.height} in ${b.config}, first look ${t1 - t} ms, full size ${t2 - t1} ms, as shot ${r.kelvin} K; native memory $m0 to ${Debug.getNativeHeapAllocatedSize() / 1_000_000} MB, app ${Debug.getPss() / 1000} MB")
            assertEquals(Bitmap.Config.RGBA_F16, b.config); assertTrue(b.width > 4000)
            val j = RawFile.preview(f)!!; val x = Bitmap.createScaledBitmap(Imaging.copy(b), 600, 400, true); val y = Bitmap.createScaledBitmap(Imaging.copy(j), 600, 400, true); val far = mean(x, y); say("   against the camera's own picture: ${"%.1f".format(far)} levels apart on average"); assertTrue(far < 14)
            keep(Bitmap.createScaledBitmap(Imaging.copy(b), 1200, 800, true), "raw-${n.take(6)}"); keep(Bitmap.createScaledBitmap(Imaging.copy(j), 1200, 800, true), "raw-${n.take(6)}-camera")
            // Changing a setting leaves the file alone and is quick: the colors are not worked out again.
            val t3 = SystemClock.elapsedRealtime(); val w = r.develop(d.copy(kelvin = 3200, ev = 1f)); val t4 = SystemClock.elapsedRealtime(); r.quick(d.copy(kelvin = 3200)); val t5 = SystemClock.elapsedRealtime(); val again = r.develop(d); assertTrue("the same numbers must give the same picture", again.sameAs(b)); assertFalse(w.sameAs(b))
            say("   new white balance and exposure: full size ${t4 - t3} ms, while the finger moves ${t5 - t4} ms"); assertEquals("the NEF was changed", sha, Pack.sha256(f)); r.close() }
        // Depth: how many different grays survive in the deepest shadows, lifted afterwards.
        val r = RawFile(app, nef("iss042e297200.NEF")); val deep = Bitmap.createBitmap(r.develop(r.start().copy(ev = -3f)), 1500, 1000, 900, 700); val flat = Imaging.copy(deep); val g = Grade.of(P.EXPOSURE to 100)
        fun grays(b: Bitmap) = px(Compositor.full(Scene(b, listOf(adjust(b, g))))).map { Color.green(it) }.toSet().size
        val a = grays(deep); val c = grays(flat); say("   shadows three stops down, lifted again: $a green levels from the RAW depth, $c from 8 bits"); assertTrue(a >= c); r.close()
        val s = Photos.decode(app, Uri.fromFile(nef("iss030e122639.NEF")), 360)!!; assertEquals(360, s.width)
    }

    @Test fun r2_rawInTheEditor() {
        val f = nef("iss042e297200.NEF"); val a = open(EditorActivity::class.java) { putExtra(EditorActivity.EXTRA_URI, Uri.fromFile(f).toString()); putExtra(EditorActivity.EXTRA_TOOL, "adjust") }
        until("the RAW") { a.view.image?.config == Bitmap.Config.RGBA_F16 && a.view.isSettled }; settle(a); SystemClock.sleep(500); shot("80-raw"); count(a, "RAW", a.view)
        val b0 = a.view.image!!; slide(a, "Exposure", 0.12f); until("the exposure") { a.view.image !== b0 && a.view.standIn == null }; settle(a); shot("81-raw-exposure")
        val b1 = a.view.image!!; press(a, "Tungsten"); until("the white balance") { a.view.image !== b1 }; settle(a); shot("82-raw-tungsten"); press(a, "Undo"); until("undo") { a.view.image !== b1 || true }; settle(a); ui { assertEquals(b1.width, a.view.image!!.width) }
        press(a, "Light"); settle(a); slide(a, "Shadows", 0.2f); settle(a); press(a, "Save"); until("the file size") { find(a.window.decorView, "The file will be", true) != null }; shot("83-raw-save")
        val n0 = SystemClock.elapsedRealtime(); ui { a.finish() }; SystemClock.sleep(4000)
        // The draft keeps the file and the numbers, not a copy of the picture.
        val d = Drafts.list(app).first(); val files = d.dir.listFiles()!!; say("a RAW draft holds ${files.sumOf { it.length() } / 1000} KB for a ${f.length() / 1000} KB file: ${files.joinToString { it.name }}"); assertTrue(files.none { it.name.endsWith(".deep") }); assertTrue(files.sumOf { it.length() } < f.length() + 3_000_000)
        val sh = Shelf(d.dir, app); val h = History(File(app.cacheDir, "h11").apply { mkdirs() }, 1L shl 30); val o = Drafts.open(app, d, sh, h)!!; assertEquals(Bitmap.Config.RGBA_F16, o.state.ground.raw.config); assertTrue(o.state.ground.dev!!.ev > 0.5f); sh.close()
        // A batch takes RAW files among the others.
        val out = Batch.run(app, Photos.decode(app, Uri.fromFile(f))!!, BatchPlan(look = Looks.byId("silver")!!.grade, side = 2048)); assertEquals(2048, max(out.width, out.height)); keep(Bitmap.createScaledBitmap(out, 1024, out.height * 1024 / out.width, true), "raw-batch"); Drafts.delete(d)
    }
}
