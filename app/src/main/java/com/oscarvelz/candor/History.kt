package com.oscarvelz.candor

import android.graphics.Bitmap
import android.graphics.Matrix
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.IdentityHashMap
import kotlin.math.min

/** The whole editor at one moment. Bitmaps are shared with the live editor, never copied. */
class EditorState(val ground: Ground, val layers: List<PLayer>, val texts: List<TLayer>, val selected: Int) {
    /** The picture inside the frame, made when first asked for. */
    val base: Bitmap by lazy { Frames.render(ground.raw, ground.crop) }
}

/**
 * Undo and redo. Until 1.4.0 each step copied every bitmap and wrote it
 * as PNG, so moving a slider on a 12 megapixel photo cost seconds and
 * eight steps were kept. A step is now a list of references: it is
 * instant, and only pixels that really changed take room. When those
 * grow past [ramBudget] the oldest go to a scratch file, byte for byte.
 *
 * Every step has a name and an hour, and any of them can be gone back to.
 * A draft keeps them, so closing the app does not close the history.
 */
class History(private val dir: File, private val ramBudget: Long, private val diskBudget: Long = 1_200_000_000L) {

    /** A bitmap that may be sleeping on disk. */
    private inner class Pixels(var bmp: Bitmap?, private val dev: RawDev? = null) {
        val w = bmp!!.width; val h = bmp!!.height; val kind = bmp!!.config ?: Bitmap.Config.ARGB_8888; val bytes = bmp!!.rowBytes.toLong() * h
        var file: File? = null
        fun get(): Bitmap = bmp ?: (if (dev != null) shelf?.develop(dev)?.also { bmp = it } else null) ?: Bitmap.createBitmap(w, h, kind).also { b ->
            RandomAccessFile(file!!, "r").use { f -> b.copyPixelsFromBuffer(f.channel.map(FileChannel.MapMode.READ_ONLY, 0, bytes)) }
            b.setHasAlpha(clear); bmp = b
        }
        private val clear = bmp!!.hasAlpha()
        fun sleep(): Boolean {
            val b = bmp ?: return true
            // A RAW photo is developed again from its file: nothing to write.
            if (dev != null && shelf != null) { bmp = null; return true }
            if (kind != Bitmap.Config.ARGB_8888 && kind != Bitmap.Config.RGBA_F16) return false
            if (file == null) {
                val f = File(dir, "p${System.nanoTime()}.raw")
                try {
                    RandomAccessFile(f, "rw").use { r ->
                        r.setLength(bytes)
                        val m: ByteBuffer = r.channel.map(FileChannel.MapMode.READ_WRITE, 0, bytes)
                        b.copyPixelsToBuffer(m)
                    }
                } catch (e: Exception) { f.delete(); return false }
                file = f
            }
            bmp = null
            return true
        }
    }

    /** One moment: either its bitmaps are here, or it waits in the draft folder as text and files. */
    private inner class Step(s: EditorState?, val kept: JSONObject? = null) {
        val base = s?.let { hold(it.ground.raw, it.ground.dev) }; val dev = s?.ground?.dev
        val crop = s?.ground?.crop; val link = s?.ground?.link?.let { Matrix(it) }
        val layers = s?.layers?.map { it.snap() } ?: emptyList()
        val own = layers.map { l -> listOfNotNull(l.bitmap, l.srcBitmap, l.alphaMask).map { hold(it) } }
        val texts = s?.texts?.map { it.copy() } ?: emptyList()
        val selected = s?.selected ?: -1
        fun all(): Sequence<Pixels> = sequence { base?.let { yield(it) }; for (o in own) yieldAll(o) }
        fun state(): EditorState = kept?.let { shelf!!.state(it) } ?: EditorState(Ground(base!!.get(), crop!!, Matrix(link!!), dev), layers.map { it.snap() }, texts.map { it.copy() }, selected)
    }

    /** A line of the history as shown: what was done and when. */
    class Mark(val label: String, val at: Long)

    private val known = IdentityHashMap<Bitmap, Pixels>()
    private val marks = arrayListOf(Mark("Opened", System.currentTimeMillis()))
    /** Same length as [marks]. The one at [now] is what the editor shows, so it is left empty until someone moves away. */
    private val steps = arrayListOf<Step?>(null)
    private var now = 0
    var shelf: Shelf? = null

    private fun hold(b: Bitmap, dev: RawDev? = null): Pixels = known.getOrPut(b) { Pixels(b, dev) }

    val canUndo: Boolean @Synchronized get() = now > 0
    val canRedo: Boolean @Synchronized get() = now < marks.lastIndex
    val depth: Int @Synchronized get() = now
    val list: List<Mark> @Synchronized get() = marks.toList()

    /** Remember the editor as it stands, before the change called [label]. */
    @Synchronized fun push(s: EditorState, label: String = "Edit") {
        while (marks.size > now + 1) { marks.removeAt(marks.lastIndex); steps.removeAt(steps.lastIndex) }
        steps[now] = Step(s); marks.add(Mark(label, System.currentTimeMillis())); steps.add(null); now++
        while (marks.size > MAX) cutOldest()
    }

    private fun cutOldest() { steps.removeAt(0); marks.removeAt(0); marks[0] = Mark(marks[0].label, marks[0].at); now-- }

    /** Take back the last push: the gesture it announced changed nothing. */
    @Synchronized fun drop() { if (now > 0 && now == marks.lastIndex) { marks.removeAt(now); steps.removeAt(now); now--; steps[now] = null } }

    /** Go to any line of the history. [live] is what the editor shows now. */
    @Synchronized fun go(to: Int, live: EditorState): EditorState? {
        if (to == now || to !in marks.indices) return null
        steps[now] = Step(live); val s = steps[to]!!.state(); now = to; steps[to] = null
        return s
    }

    fun undo(live: EditorState): EditorState? = go(depth - 1, live)
    fun redo(live: EditorState): EditorState? = go(depth + 1, live)

    /** Off the UI thread: keep memory and disk inside their budgets. [live] is what the editor shows now. */
    @Synchronized fun trim(live: EditorState) {
        val lively = java.util.Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
        lively.add(live.ground.raw)
        for (l in live.layers) { lively.add(l.bitmap); lively.add(l.srcBitmap); l.alphaMask?.let { lively.add(it) } }
        // Oldest first.
        val order = LinkedHashSet<Pixels>(); for (s in steps) s?.let { order.addAll(it.all()) }
        var ram = order.filter { it.bmp != null && it.bmp !in lively }.sumOf { it.bytes }
        for (p in order) {
            if (ram <= ramBudget) break
            val b = p.bmp ?: continue
            // A layer in a step still points at its bitmap, so only base pictures can truly sleep.
            if (b in lively || !isBaseOnly(p)) continue
            if (p.sleep()) { known.remove(b); ram -= p.bytes }
        }
        while (order.filter { it.file != null }.sumOf { it.bytes } > diskBudget && now > 1) {
            cutOldest()
            val left = LinkedHashSet<Pixels>(); for (s in steps) s?.let { left.addAll(it.all()) }
            order.retainAll(left)
        }
        // Forget what no step uses any more, and delete its file.
        val used = java.util.Collections.newSetFromMap(IdentityHashMap<Pixels, Boolean>())
        for (s in steps) s?.let { used.addAll(it.all()) }
        known.entries.removeAll { it.value !in used }
        val files = used.mapNotNull { it.file?.name }.toSet()
        dir.listFiles()?.forEach { if (it.name.endsWith(".raw") && it.name !in files) it.delete() }
    }

    private fun isBaseOnly(p: Pixels): Boolean = steps.none { s -> s != null && s.own.any { p in it } }

    /** The history as text for the draft; its pictures go to [shelf]. Older steps are left out once they need more than [room] bytes. */
    fun json(live: EditorState, shelf: Shelf, room: Long = 500_000_000L): JSONObject {
        val (m, st, at) = synchronized(this) { Triple(marks.toList(), steps.toList(), now) }
        val out = arrayOfNulls<JSONObject>(m.size); var from = 0
        out[at] = shelf.json(live)
        for (i in m.indices.reversed()) { if (i == at) continue
            // What cannot be read any more ends the kept history there; the draft itself is safe.
            out[i] = try { st[i]!!.kept ?: shelf.json(st[i]!!.state()) } catch (e: Exception) { null }
            if (out[i] == null || (i < at && shelf.size() > room)) { from = i + 1; break } }
        from = min(from, at)
        return JSONObject().apply { put("now", at - from)
            put("steps", JSONArray().also { a -> for (i in from until m.size) a.put(JSONObject().apply { put("label", m[i].label); put("at", m[i].at); put("state", out[i] ?: JSONObject()) }) }) }
    }

    /** Take over a kept history. The step it stands on is what the editor opens. */
    @Synchronized fun load(o: JSONObject, shelf: Shelf): EditorState {
        this.shelf = shelf; val a = o.getJSONArray("steps"); val n = o.getInt("now")
        marks.clear(); steps.clear(); now = n
        for (i in 0 until a.length()) { val x = a.getJSONObject(i); marks.add(Mark(x.getString("label"), x.getLong("at"))); steps.add(if (i == n) null else Step(null, x.getJSONObject("state"))) }
        return shelf.state(a.getJSONObject(n).getJSONObject("state"))
    }

    companion object { const val MAX = 80 }
}
