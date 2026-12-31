package com.oscarvelz.candor

import android.graphics.Bitmap
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.IdentityHashMap

/** The whole editor at one moment. Bitmaps are shared with the live editor, never copied. */
class EditorState(val base: Bitmap, val original: Bitmap?, val layers: List<PLayer>, val texts: List<TLayer>, val selected: Int)

/**
 * Undo and redo. Until 1.4.0 each step copied every bitmap and wrote it
 * as PNG, so moving a slider on a 12 megapixel photo cost seconds and
 * eight steps were kept. A step is now a list of references: it is
 * instant, and only pixels that really changed take room. When those
 * grow past [ramBudget] the oldest go to a scratch file, byte for byte.
 */
class History(private val dir: File, private val ramBudget: Long, private val diskBudget: Long = 1_200_000_000L) {

    /** A bitmap that may be sleeping on disk. */
    private inner class Pixels(var bmp: Bitmap?) {
        val w = bmp!!.width; val h = bmp!!.height; val bytes = w * h * 4L
        var file: File? = null
        fun get(): Bitmap = bmp ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
            RandomAccessFile(file!!, "r").use { f -> b.copyPixelsFromBuffer(f.channel.map(FileChannel.MapMode.READ_ONLY, 0, bytes)) }
            bmp = b
        }
        fun sleep(): Boolean {
            val b = bmp ?: return true
            if (b.config != Bitmap.Config.ARGB_8888) return false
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

    private inner class Step(s: EditorState) {
        val base = hold(s.base)
        val original = s.original?.let { hold(it) }
        val layers = s.layers.map { it.snap() }
        val own = layers.map { l -> listOfNotNull(l.bitmap, l.srcBitmap, l.alphaMask).map { hold(it) } }
        val texts = s.texts.map { it.copy() }
        val selected = s.selected
        fun all(): Sequence<Pixels> = sequence { yield(base); original?.let { yield(it) }; for (o in own) yieldAll(o) }
        fun state() = EditorState(base.get(), original?.get(), layers.map { it.snap() }, texts.map { it.copy() }, selected)
    }

    private val known = IdentityHashMap<Bitmap, Pixels>()
    private val undo = ArrayList<Step>()
    private val redo = ArrayList<Step>()

    private fun hold(b: Bitmap): Pixels = known.getOrPut(b) { Pixels(b) }

    val canUndo: Boolean @Synchronized get() = undo.isNotEmpty()
    val canRedo: Boolean @Synchronized get() = redo.isNotEmpty()
    val depth: Int @Synchronized get() = undo.size

    /** Remember the editor as it stands, before a change. */
    @Synchronized fun push(s: EditorState) {
        undo.add(Step(s)); redo.clear()
        while (undo.size > MAX) undo.removeAt(0)
    }

    /** Take back the last push: the gesture it announced changed nothing. */
    @Synchronized fun drop() { if (undo.isNotEmpty()) undo.removeAt(undo.lastIndex) }

    @Synchronized fun undo(now: EditorState): EditorState? {
        if (undo.isEmpty()) return null
        redo.add(Step(now)); return undo.removeAt(undo.lastIndex).state()
    }

    @Synchronized fun redo(now: EditorState): EditorState? {
        if (redo.isEmpty()) return null
        undo.add(Step(now)); return redo.removeAt(redo.lastIndex).state()
    }

    /** Off the UI thread: keep memory and disk inside their budgets. [live] is what the editor shows now. */
    @Synchronized fun trim(live: EditorState) {
        val lively = java.util.Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())
        lively.add(live.base); live.original?.let { lively.add(it) }
        for (l in live.layers) { lively.add(l.bitmap); lively.add(l.srcBitmap); l.alphaMask?.let { lively.add(it) } }
        // Oldest undo first, then redo from the far end.
        val order = LinkedHashSet<Pixels>()
        for (s in undo) order.addAll(s.all()); for (s in redo) order.addAll(s.all())
        var ram = order.filter { it.bmp != null && it.bmp !in lively }.sumOf { it.bytes }
        for (p in order) {
            if (ram <= ramBudget) break
            val b = p.bmp ?: continue
            // A layer in a step still points at its bitmap, so only base pictures can truly sleep.
            if (b in lively || !isBaseOnly(p)) continue
            if (p.sleep()) { known.remove(b); ram -= p.bytes }
        }
        while (order.filter { it.file != null }.sumOf { it.bytes } > diskBudget && undo.size > 1) {
            undo.removeAt(0)
            val left = LinkedHashSet<Pixels>()
            for (s in undo) left.addAll(s.all()); for (s in redo) left.addAll(s.all())
            order.retainAll(left)
        }
        // Forget what no step uses any more, and delete its file.
        val used = java.util.Collections.newSetFromMap(IdentityHashMap<Pixels, Boolean>())
        for (s in undo) used.addAll(s.all()); for (s in redo) used.addAll(s.all())
        known.entries.removeAll { it.value !in used }
        val files = used.mapNotNull { it.file?.name }.toSet()
        dir.listFiles()?.forEach { if (it.name.endsWith(".raw") && it.name !in files) it.delete() }
    }

    private fun isBaseOnly(p: Pixels): Boolean = undo.none { s -> s.own.any { p in it } } && redo.none { s -> s.own.any { p in it } }

    companion object { const val MAX = 60 }
}
